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
# scripts/test/deploy-swap-test.sh.
set -euo pipefail
# Also inside $(...), where a check that fails must not be passed over
shopt -s inherit_errexit
# A lost SSH connection must not stop it halfway
trap '' HUP PIPE

root=${DEPLOY_ROOT:-}
app=$root/opt/railradius
state=$root/var/lib/railradius-deploy
incoming=$state/incoming
refreshed=$root/var/lib/railradius-refresh/outgoing
stage=$state/stage
last=$state/last-deploy
data_releases=$state/data-releases
data_releases_kept=3
auto_deploy=$root/etc/railradius-refresh/auto-deploy
health_url=${DEPLOY_HEALTH_URL:-http://127.0.0.1:8080/api/health}
# Starting from the store takes ~3 s, plus the JVM; a minute leaves room for a slow disk
health_timeout=${DEPLOY_HEALTH_TIMEOUT:-60}
poll_seconds=${DEPLOY_POLL_SECONDS:-2}
data_files="gtfs-store.bin moved-stations.tsv rail-tracks.bin rail-tiles.pmtiles untimed-lines.json station-names.json"
# The refresh runs as a user of its own, who must not be able to install code
refreshed_files="gtfs-store.bin gtfs-store.bin.build.json moved-stations.tsv"

say() { echo "deploy: $*" || true; }
die() { echo "deploy: $*" >&2 || true; exit 1; }

known_data() { case " $data_files " in *" $1 "*) return 0 ;; esac; return 1; }

# target <uploaded name>: where it goes; fails for a name this script does not install
target() {
    case "$1" in
        railradius.jar) echo "$app/railradius.jar" ;;
        # The search engine (#273), which the jar loads from there (RAILRADIUS_ENGINE_DIR in the unit)
        librailradius_engine.so) echo "$app/librailradius_engine.so" ;;
        frontend.tar) echo "$app/frontend" ;;
        *.build.json) known_data "${1%.build.json}" && echo "$app/data/$1" ;;
        *) known_data "$1" && echo "$app/data/$1" ;;
    esac
}

healthy() {
    local waited=0
    while (( waited < health_timeout )); do
        curl -sf --max-time 5 -o /dev/null "$health_url" && return 0
        sleep "$poll_seconds"
        waited=$(( waited + poll_seconds ))
    done
    return 1
}

# The page's files are dated when they go into place, here and in install_one: a browser asks for each with the date of
# the copy it has, and gets "not modified" for a file that isn't newer. With their own dates, restored files would leave
# visitors with the newer page's scripts, which import modules that are gone, and a reload would not help.
# Each name leaves the record once restored: a rollback cut off and run again would take it for one without a .prev and
# delete it
restore() {
    [[ -s "$last" ]] || die "nothing to roll back: no record of a last deploy"
    local name to names
    names=$(cat "$last")
    # Weekly stores since then are the newer code's, which the older may not read
    case " ${names//$'\n'/ } " in *" gtfs-store.bin "*) rm -rf "$data_releases" ;; esac
    for name in $names; do
        to=$(target "$name")
        # Before anything goes, so that a rollback this stops can be run again, and the page is never served undated
        [[ "$name" != frontend.tar || ! -e "$to.prev" ]] || find "$to.prev" -type f -exec touch {} +
        rm -rf "$to"
        if [[ -e "$to.prev" ]]; then
            mv -T "$to.prev" "$to"
            sed -i 1d "$last"
            say "restored $name"
        else
            sed -i 1d "$last"
            say "removed $name (there was none before)"
        fi
    done
    rm -f "$last"
    systemctl restart railradius
    healthy || die "rolled back, but still not healthy: journalctl -u railradius"
    say "rolled back, healthy again"
}

# The newest first; one without NAMES is of a deploy that was stopped before it replaced anything
data_release_folders() {
    [[ -d "$data_releases" ]] || return 0
    find "$data_releases" -mindepth 2 -maxdepth 2 -name NAMES | xargs -r dirname | sort -r
}

# Can be cut off and run again at any point: a file listed as replaced that is not in the folder is back in place
restore_data() {
    local release was name to
    release=$(data_release_folders | sed -n 1p)
    [[ -n "$release" ]] || die "nothing to roll back: no record of a deploy of data alone"
    while read -r was name; do
        to=$(target "$name")
        if [[ $was == new ]]; then
            rm -f "$to"
            say "removed $name (there was none before)"
        elif [[ "$release/$name" -ef "$to" ]]; then
            # Stopped before the new file came, so both names are the old one, which mv refuses
            rm "$release/$name"
        elif [[ -e "$release/$name" ]]; then
            mv -T "$release/$name" "$to" || die "could not restore $name; run rollback-data again"
            say "restored $name"
        fi
    done < "$release/NAMES"
    rm -rf "$release"
    systemctl restart railradius
    healthy || die "data rolled back, but still not healthy: journalctl -u railradius"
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
        [[ "$name" == SHA256SUMS ]] || target "$name" > /dev/null || die "$name is not a file this script installs"
        cp -P "$path" "$stage/$name"
        [[ -f "$stage/$name" && ! -L "$stage/$name" ]] || die "$name is not a regular file"
        [[ "$name" == SHA256SUMS ]] || names="$names $name"
    done
    [[ -f "$stage/SHA256SUMS" ]] || die "no SHA256SUMS in $1"
    [[ -n "$names" ]] || die "nothing to deploy in $1"
    for name in $names; do
        # sha256sum marks binary-mode lines with * instead of a second space (Git Bash does so by default)
        grep -qE "^[0-9a-f]{64} [ *]$name\$" "$stage/SHA256SUMS" || die "$name is not in SHA256SUMS"
    done
    # Only the lines of these names: root must read no other file for a user of its folder
    for name in $names; do grep -E "^[0-9a-f]{64} [ *]$name\$" "$stage/SHA256SUMS"; done > "$stage/checked"
    (cd "$stage" && sha256sum --quiet -c checked) || die "checksums do not match; nothing changed"
    # Links in the served folder could expose any file of the server, and Spring would follow them
    if [[ -f "$stage/frontend.tar" ]] && tar -tvf "$stage/frontend.tar" | grep -q '^[lh]'; then
        die "frontend.tar holds links; nothing changed"
    fi
    echo "$names"
}

# install_one <name> [data release folder]: the staged file or folder in place, the old one as .prev or in the folder
install_one() {
    local name=$1 release=${2:-} to new
    to=$(target "$name")
    new=$stage/$name.new
    if [[ -n "$release" ]]; then
        # Moved, not copied, so a full disk stops nothing here, and the app never lacks the file: the old one gets a
        # second name in the folder, then the new one takes its place in one step
        chown railradius:railradius "$stage/$name"
        chmod 644 "$stage/$name"
        if [[ -e "$to" ]]; then
            ln "$to" "$release/$name" 2> /dev/null || cp -p "$to" "$release/$name"
            echo "replaced $name" >> "$release/NAMES"
        else
            echo "new $name" >> "$release/NAMES"
        fi
        # Not earlier: without a record of this deploy it would undo the one before
        halfway=restore_data
        mv -T "$stage/$name" "$to"
        say "installed $name"
        return
    fi
    if [[ "$name" == frontend.tar ]]; then
        mkdir "$new"
        tar -xmf "$stage/$name" -C "$new" --no-same-owner --no-same-permissions
        # root's, not the app's user's: the app only reads it (GHSA-x7ww-3jj4-m2gh)
        chown -R root:root "$new"
        chmod -R u=rwX,go=rX "$new"
    elif [[ "$name" == railradius.jar || "$name" == librailradius_engine.so ]]; then
        install -m 644 -o root -g root "$stage/$name" "$new"
    else
        install -m 644 -o railradius -g railradius "$stage/$name" "$new"
    fi
    rm -rf "$to.prev"
    if [[ -e "$to" || -L "$to" ]]; then mv -T "$to" "$to.prev"; fi
    mv -T "$new" "$to"
    echo "$name" >> "$last"
    say "installed $name"
}

only_data() { local name; for name; do known_data "${name%.build.json}" || return 1; done; }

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

lock_holder_runs() {
    local pid
    pid=$(cat "$state/lock/pid" 2> /dev/null) || return 1
    # Its number may belong to another program by now
    { tr '\0' ' ' < "/proc/$pid/cmdline"; } 2> /dev/null | grep -q deploy-swap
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
    rm -rf "$state/lock"
    exit "$code"
}

mkdir -p "$state"
# One at a time: the refresh's deploy and one from the dev machine would replace each other's staged files
if ! mkdir "$state/lock" 2> /dev/null; then
    ! lock_holder_runs || die "another deploy is going on"
    say "removing the lock of a deploy that was cut off"
fi
echo $$ > "$state/lock/pid"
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
    refresh) names=$(take_refreshed) ;;
    "") names=$(take_upload "$incoming") ;;
    *) die "usage: $0 [refresh | rollback | rollback-data]" ;;
esac

undo=rollback
# shellcheck disable=SC2086
if only_data $names; then
    undo=rollback-data
    release=$data_releases/$(date -u +%Y-%m-%dT%H%M%SZ)
    (umask 077 && mkdir -p "$release")
    for name in $names; do install_one "$name" "$release"; done
    data_release_folders | sed "1,${data_releases_kept}d" | while read -r folder; do rm -rf "$folder"; done
else
    case " $names " in *" gtfs-store.bin "*) rm -rf "$data_releases" ;; esac
    : > "$last"
    halfway=restore
    for name in $names; do install_one "$name"; done
fi
rm -rf "$stage"
# The refresh's folder is its user's, who could have made it a link by now: left as it is
[[ "${1:-}" == refresh ]] || rm -f "$incoming"/*
systemctl restart railradius
if healthy; then
    halfway=
    say "healthy; the replaced files are kept (undo: sudo railradius-deploy-swap $undo)"
else
    say "not healthy within ${health_timeout} s; rolling back"
    halfway=
    if [[ $undo == rollback ]]; then restore; else restore_data; fi
    exit 1
fi
