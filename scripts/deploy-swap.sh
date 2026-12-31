#!/usr/bin/env bash
# Server half of scripts/deploy.sh (#182): moves what the dev machine uploaded into place, keeps each replaced file as
# .prev, restarts the service and waits for /api/health. If the app does not come up healthy, it puts the .prev files
# back and restarts again. provision.sh installs it as /usr/local/sbin/railradius-deploy-swap (root:root) and lets the
# admin user run it, and only it, through sudo without a password:
#   sudo railradius-deploy-swap            install what is in /var/lib/railradius-deploy/incoming/
#   sudo railradius-deploy-swap refresh    install the store the data refresh has ready (scripts/server-refresh.sh)
#   sudo railradius-deploy-swap rollback   undo the last deploy of code, and of data that came with it
#   sudo railradius-deploy-swap rollback-data   undo the last deploy of data alone; again for the one before, up to 3
#
# Data deployed alone (the weekly refresh) must not use up the way back from a code release, so it has its own: what it
# replaces goes into a dated folder under data-releases/, of which the last 3 stay. A code deploy that brings a store
# empties them, as the new code may not read the old format.
#
# It runs as root on files the admin user uploaded, so it takes no paths: only the names below, each listed in
# SHA256SUMS. It copies them without following links into its own root-only folder first and checks them there, and
# moves them into place with mv -T, so a link planted in incoming/ or in data/ (the app's user's)
# cannot make root read or write another file.
#
# DEPLOY_ROOT prefixes every path, and DEPLOY_HEALTH_URL / DEPLOY_HEALTH_TIMEOUT / DEPLOY_POLL_SECONDS can be set, for
# scripts/test/deploy-swap-test.sh and deploy-swap-cut-off-test.sh.
set -euo pipefail
# Also inside $(...), where a check that fails must not be passed over
shopt -s inherit_errexit
# A lost SSH connection must not stop it halfway
trap '' HUP PIPE
# With an exit code of its own, so that undo_half sees it was stopped
trap 'exit 143' TERM INT

root=${DEPLOY_ROOT:-}
app=$root/opt/railradius
state=$root/var/lib/railradius-deploy
incoming=$state/incoming
refreshed=$root/var/lib/railradius-refresh/outgoing
stage=$state/stage
last=$state/last-deploy
# There from before a deploy's first file until the app is healthy on it: the undo and its record
unproven=$state/unproven
data_releases=$state/data-releases
data_releases_kept=3
auto_deploy=$root/etc/railradius-refresh/auto-deploy
health_url=${DEPLOY_HEALTH_URL:-http://127.0.0.1:8080/api/health}
# Starting from the store takes ~3 s, plus the JVM; a minute leaves room for a slow disk
health_timeout=${DEPLOY_HEALTH_TIMEOUT:-60}
poll_seconds=${DEPLOY_POLL_SECONDS:-2}
# The base map, about 11 GB: moved where the others are copied, and only one old copy of it is kept
base_tiles=base-tiles.pmtiles
data_files="gtfs-store.bin moved-stations.tsv timetable-updates.zip rail-tracks.bin rail-tiles.pmtiles untimed-lines.json station-names.json water-mask.bin graph-layout.tsv.gz $base_tiles"
# The refresh runs as a user of its own, who must not be able to install code
refreshed_files="gtfs-store.bin gtfs-store.bin.build.json moved-stations.tsv timetable-updates.zip"
# Root's, as provision.sh installs it, like the folder it is in
source "$app/lib/work-lock.sh"

say() { echo "deploy: $*" || true; }
die() { echo "deploy: $*" >&2 || true; exit 1; }

# Also a data file's build info, and the base map's checksum (#482)
known_data() {
    local name=${1%.build.json}
    [[ $name != "$base_tiles.sha256" ]] || name=$base_tiles
    case " $data_files " in *" $name "*) return 0 ;; esac
    return 1
}

# target <uploaded name>: where it goes; fails for a name this script does not install
target() {
    case "$1" in
        railradius.jar) echo "$app/railradius.jar" ;;
        # The search engine (#273), which the jar loads from there (RAILRADIUS_ENGINE_DIR in the unit)
        librailradius_engine.so) echo "$app/librailradius_engine.so" ;;
        frontend.tar) echo "$app/frontend" ;;
        *) known_data "$1" && echo "$app/data/$1" ;;
    esac
}

healthy() {
    local until=$(( SECONDS + health_timeout ))
    while (( SECONDS < until )); do
        curl -sf --max-time 5 -o /dev/null "$health_url" && return 0
        sleep "$poll_seconds"
    done
    return 1
}

# The page's files are dated when they go into place, here and in install_one: a browser asks for each with the date of
# the copy it has, and gets "not modified" for a file that isn't newer. With their own dates, restored files would leave
# visitors with the newer page's scripts, which import modules that are gone, and a reload would not help.
restore() {
    [[ -s "$last" ]] || die "nothing to roll back: no record of a last deploy"
    # Weekly stores since then are the newer code's, which the older may not read
    ! grep -qE '(^| )gtfs-store\.bin$' "$last" || rm -rf "$data_releases"
    name_changes
    put_back "$last" prev_of
    rm -f "$last"
    drop_mark restore
    systemctl restart railradius
    healthy || die "rolled back, but still not healthy: journalctl -u railradius"
    say "rolled back, healthy again"
}

prev_of() { echo "$(target "$1").prev"; }

# drop_mark restore|restore_data: removes the mark of a cut off deploy that this undo is for. After a cut, an undo of
# the other kind by hand must leave it, so that the next deploy still undoes that first
drop_mark() { ! grep -q "^$1 " "$unproven" 2> /dev/null || rm -f "$unproven"; }

# A record from before 2026-12-24 holds only the names, which would say nothing any more once a file is back
name_changes() {
    local was name
    grep -qv ' ' "$last" || return 0
    while read -r was name; do
        [[ -n "$name" ]] || { name=$was; [[ -e "$(prev_of "$name")" ]] && was=replaced || was=new; }
        echo "$was $name"
    done < "$last" > "$last.named"
    mv -T "$last.named" "$last"
}

# put_back <record> <command>: undoes the deploy whose record names each file it "replaced" or that was "new"; the
# command says where the old one of a name is. It can be cut off and run again at any point: a replaced file without an
# old one is back in place already
put_back() {
    local was name to old
    while read -r was name; do
        to=$(target "$name")
        old=$("$2" "$name")
        if [[ $was == new ]]; then
            rm -rf "$to"
            say "removed $name (there was none before)"
        elif [[ "$old" -ef "$to" ]]; then
            # Stopped before the new file came, so both names are the old one, which mv refuses
            rm "$old"
        elif [[ -e "$old" ]]; then
            # Before it moves, so that the page is never served undated. The jar's date tells which stores it can read
            case "$name" in
                frontend.tar) find "$old" -type f -exec touch {} +; rm -rf "$to" ;;
                railradius.jar) touch "$old" ;;
            esac
            mv -T "$old" "$to" || die "could not restore $name; run the same command again"
            say "restored $name"
        fi
    done < "$1"
}

# The newest first; one without NAMES is of a deploy that was stopped before it replaced anything
data_release_folders() {
    [[ -d "$data_releases" ]] || return 0
    find "$data_releases" -mindepth 2 -maxdepth 2 -name NAMES | xargs -r dirname | sort -r
}

in_release() { echo "$release/$1"; }

restore_data() {
    local release well=yes
    release=$(data_release_folders | sed -n 1p)
    [[ -n "$release" ]] || die "nothing to roll back: no record of a deploy of data alone"
    put_back "$release/NAMES" in_release
    systemctl restart railradius
    healthy || well=no
    # Only now: run again after a cut, it must not go one deploy further back
    rm -rf "$release"
    drop_mark restore_data
    [[ $well == yes ]] || die "data rolled back, but still not healthy: journalctl -u railradius"
    say "data rolled back, healthy again"
}

# take_upload <folder>: the upload, copied into stage/ and checked there; prints the names to install
take_upload() {
    local path name names=""
    [[ -d "$1" && ! -L "$1" ]] || die "nothing to deploy: no folder $1"
    rm -rf "$stage"
    (umask 077 && mkdir "$stage")
    for path in "$1"/*; do
        [[ -e "$path" || -L "$path" ]] || continue
        name=${path##*/}
        # An upload of the base map that broke off, which the next one resumes
        [[ "$name" != *.part ]] || continue
        [[ "$name" == SHA256SUMS ]] || target "$name" > /dev/null || die "$name is not a file this script installs"
        # Before the copy too, which would wait for a pipe's writer for ever
        [[ -f "$path" && ! -L "$path" ]] || die "$name is not a regular file"
        if [[ "$name" == "$base_tiles" ]]; then
            # A copy would take the disk space twice and minutes. Not one that has a second name, as the file there
            # would get the permissions of this one; asked in stage/, where only root can change it any more
            mv -T "$path" "$stage/$name"
            [[ $(stat -c %h "$stage/$name") == 1 ]] || die "$name has another name elsewhere"
        else
            # With its date: a refreshed store's is when it was built
            cp -P --preserve=timestamps "$path" "$stage/$name"
        fi
        [[ -f "$stage/$name" && ! -L "$stage/$name" ]] || die "$name is not a regular file"
        [[ "$name" == SHA256SUMS ]] || names="$names $name"
    done
    [[ -f "$stage/SHA256SUMS" ]] || die "no SHA256SUMS in $1"
    [[ -n "$names" ]] || die "nothing to deploy in $1"
    # Only the lines of these names: root must read no other file for a user of its folder
    for name in $names; do
        # sha256sum marks binary-mode lines with * instead of a second space (Git Bash does so by default)
        grep -E "^[0-9a-f]{64} [ *]$name\$" "$stage/SHA256SUMS" >> "$stage/checked" || die "$name is not in SHA256SUMS"
    done
    (cd "$stage" && sha256sum --quiet -c checked) || die "checksums do not match; nothing changed"
    # Links in the served folder could expose any file of the server, and Spring would follow them
    if [[ -f "$stage/frontend.tar" ]]; then
        tar -tvf "$stage/frontend.tar" > "$stage/listing"
        ! grep -q '^[lh]' "$stage/listing" || die "frontend.tar holds links; nothing changed"
    fi
    echo "$names"
}

# install_one <name> <record> <undo> <command>: the staged file or folder in place, the old one where the command says,
# both noted in the record. From then on, undo_half runs <undo>
install_one() {
    local name=$1 record=$2 to old new=$stage/$1 owner=railradius
    to=$(target "$name")
    old=$("$4" "$name")
    # Moved, not copied, so that a full disk stops nothing once the upload is in stage/
    if [[ "$name" == frontend.tar ]]; then
        new=$stage/frontend.new
        mkdir "$new"
        tar -xmf "$stage/$name" -C "$new" --no-same-owner --no-same-permissions
        # root's, not the app's user's: the app only reads it (GHSA-x7ww-3jj4-m2gh)
        chown -R root:root "$new"
        chmod -R u=rwX,go=rX "$new"
    else
        case "$name" in
            # Dated when it goes into place: a store built before that may have a format it doesn't read
            railradius.jar) owner=root; touch "$new" ;;
            librailradius_engine.so) owner=root ;;
        esac
        chown "$owner:$owner" "$new"
        chmod 644 "$new"
    fi
    rm -rf "$old"
    local entry="new $name"
    if [[ -e "$to" ]]; then
        # A file gets its second name first, then the new one takes its place in one step, so the app never lacks it.
        # A folder can't have two
        if [[ ! -d "$to" ]] && ! ln "$to" "$old" 2> /dev/null; then
            # On another file system. A .prev never is, and there the app's user could have made it a link by now
            [[ $4 == in_release ]] || die "could not keep the old $name"
            cp -pP "$to" "$old"
        fi
        entry="replaced $name"
    fi
    # The first file of a deploy starts its record: one that fails before keeps the way back of the deploy before
    if [[ -z "${halfway:-}" ]]; then
        : > "$record"
        echo "$3 $record" > "$unproven"
    fi
    echo "$entry" >> "$record"
    # Not earlier: without a record of this deploy, the undo would take back the one before
    halfway=$3
    [[ ! -d "$to" ]] || mv -T "$to" "$old"
    mv -T "$new" "$to"
    say "installed $name"
}

only_data() { local name; for name; do known_data "$name" || return 1; done; }

# drop_other_copies <command>: all old base maps go but the one the command names, this deploy's, with their checksums
# and build info
drop_other_copies() {
    local file copy
    for file in "$base_tiles" "$base_tiles.sha256" "$base_tiles.build.json"; do
        for copy in "$app/data/$file.prev" "$data_releases"/*/"$file"; do
            [[ "$copy" == "$("$1" "$file")" ]] || rm -f "$copy"
        done
    done
}

take_refreshed() {
    local name names served=$app/data/gtfs-store.bin
    names=$(take_upload "$refreshed") || exit 1
    for name in $names; do
        case " $refreshed_files " in *" $name "*) ;; *) die "$name does not come from the data refresh" ;; esac
    done
    # A release since the build may read another format; its rollback would work, but only after a minute of downtime
    [[ "$refreshed/gtfs-store.bin" -nt "$app/railradius.jar" ]] \
        || die "the refreshed store is older than the jar; start a new one: sudo railradius-refresh run"
    ! cmp -s "$stage/gtfs-store.bin" "$served" || die "the refreshed store is served already"
    # One deployed from the dev machine since, for example
    [[ ! -e "$served" || "$refreshed/gtfs-store.bin" -nt "$served" ]] \
        || die "the served store is newer than the refreshed one; start a new one: sudo railradius-refresh run"
    echo "$names"
}

# Whatever stops a deploy halfway, what was served before comes back
undo_half() {
    local code=$?
    trap - EXIT
    if [[ $code != 0 && -n "${halfway:-}" ]]; then
        say "stopped halfway; putting back what was served before"
        # Not with "|| true": set -e would be off inside, and a step that fails would be followed by the next
        set +e
        (set -e; "$halfway")
    fi
    rm -f "$state/lock"
    exit "$code"
}

# After a power cut during a deploy: its files must not count as the good ones that the next deploy keeps
undo_unproven() {
    local undo record
    [[ -s "$unproven" ]] || return 0
    read -r undo record < "$unproven"
    if [[ -s "$record" ]]; then
        say "the last deploy was cut off before the app was healthy; undoing it first"
        "$undo"
    fi
    rm -f "$unproven"
}

mkdir -p "$state"
# One at a time: the refresh's deploy and one from the dev machine would replace each other's staged files
take_lock "$state/lock" deploy-swap || die "another deploy is going on and holds $state/lock"
trap undo_half EXIT

case "${1:-}" in
    rollback) restore; exit 0 ;;
    rollback-data)
        restore_data
        # The next run would build the same data again
        if [[ -e "$auto_deploy" ]]; then
            rm -f "$auto_deploy"
            say "the refresh no longer deploys by itself; turn it on again with: sudo railradius-refresh auto on"
        fi
        exit 0 ;;
    refresh) undo_unproven; names=$(take_refreshed) ;;
    "") undo_unproven; names=$(take_upload "$incoming") ;;
    *) die "usage: $0 [refresh | rollback | rollback-data]" ;;
esac

undo=rollback
old_of=prev_of
# shellcheck disable=SC2086
if only_data $names; then
    undo=rollback-data
    old_of=in_release
    release=$data_releases/$(date -u +%Y-%m-%dT%H%M%SZ)
    (umask 077 && mkdir -p "$release")
    for name in $names; do install_one "$name" "$release/NAMES" restore_data in_release; done
    data_release_folders | sed "1,${data_releases_kept}d" | while read -r folder; do rm -rf "$folder"; done
else
    for name in $names; do install_one "$name" "$last" restore prev_of; done
    case " $names " in *" gtfs-store.bin "*) rm -rf "$data_releases" ;; esac
fi
rm -rf "$stage"
# The refresh's folder is its user's, who could have made it a link by now: left as it is
[[ "${1:-}" == refresh ]] || find "$incoming" -mindepth 1 -maxdepth 1 ! -name '*.part' -delete
systemctl restart railradius
if healthy; then
    halfway=
    rm -f "$unproven"
    case " $names " in *" $base_tiles "*) drop_other_copies "$old_of" ;; esac
    say "healthy; the replaced files are kept (undo: sudo railradius-deploy-swap $undo)"
else
    say "not healthy within ${health_timeout} s; rolling back"
    halfway=
    if [[ $undo == rollback ]]; then restore; else restore_data; fi
    exit 1
fi
