#!/usr/bin/env bash
# Server half of scripts/deploy.sh (#182): moves what the dev machine uploaded into place, keeps each replaced file as
# .prev, restarts the service and waits for /api/health. If the app does not come up healthy, it puts the .prev files
# back and restarts again. provision.sh installs it as /usr/local/sbin/railradius-deploy-swap (root:root) and lets the
# admin user run it, and only it, through sudo without a password:
#   sudo railradius-deploy-swap            install what is in /var/lib/railradius-deploy/incoming/
#   sudo railradius-deploy-swap rollback   undo the last deploy
#
# It runs as root on files the admin user uploaded, so it takes no paths: only the names below, each listed in
# SHA256SUMS. It copies them without following links into its own root-only folder first and checks them there, and
# moves them into place with mv -T, so a link planted in incoming/ or in data/ (the app's user's)
# cannot make root read or write another file.
#
# DEPLOY_ROOT prefixes every path, and DEPLOY_HEALTH_URL / DEPLOY_HEALTH_TIMEOUT / DEPLOY_POLL_SECONDS can be set, for
# scripts/test/deploy-swap-test.sh.
set -euo pipefail

root=${DEPLOY_ROOT:-}
app=$root/opt/railradius
state=$root/var/lib/railradius-deploy
incoming=$state/incoming
stage=$state/stage
last=$state/last-deploy
health_url=${DEPLOY_HEALTH_URL:-http://127.0.0.1:8080/api/health}
# Starting from the store takes ~3 s, plus the JVM; a minute leaves room for a slow disk
health_timeout=${DEPLOY_HEALTH_TIMEOUT:-60}
poll_seconds=${DEPLOY_POLL_SECONDS:-2}
data_files="gtfs-store.bin rail-tracks.bin rail-tiles.pmtiles untimed-lines.json station-names.json"

say() { echo "deploy: $*"; }
die() { echo "deploy: $*" >&2; exit 1; }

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
        curl -sf -o /dev/null "$health_url" && return 0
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

# The upload, copied into stage/ and checked there; prints the names to install
take_upload() {
    rm -rf "$stage"
    (umask 077 && mkdir "$stage")
    local path name names=""
    for path in "$incoming"/*; do
        [[ -e "$path" || -L "$path" ]] || continue
        name=${path##*/}
        [[ "$name" == SHA256SUMS ]] || target "$name" > /dev/null || die "$name is not a file this script installs"
        cp -P "$path" "$stage/$name"
        [[ -f "$stage/$name" && ! -L "$stage/$name" ]] || die "$name is not a regular file"
        [[ "$name" == SHA256SUMS ]] || names="$names $name"
    done
    [[ -f "$stage/SHA256SUMS" ]] || die "no SHA256SUMS in $incoming"
    [[ -n "$names" ]] || die "nothing to deploy in $incoming"
    for name in $names; do
        # sha256sum marks binary-mode lines with * instead of a second space (Git Bash does so by default)
        grep -qE "^[0-9a-f]{64} [ *]$name\$" "$stage/SHA256SUMS" || die "$name is not in SHA256SUMS"
    done
    (cd "$stage" && sha256sum --quiet -c SHA256SUMS) || die "checksums do not match; nothing changed"
    # Links in the served folder could expose any file of the server, and Spring would follow them
    if [[ -f "$stage/frontend.tar" ]] && tar -tvf "$stage/frontend.tar" | grep -q '^[lh]'; then
        die "frontend.tar holds links; nothing changed"
    fi
    echo "$names"
}

# install_one <name>: the staged file or folder in place, the old one as .prev
install_one() {
    local name=$1 to new
    to=$(target "$name")
    new=$stage/$name.new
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

case "${1:-}" in
    rollback) restore; exit 0 ;;
    "") ;;
    *) die "usage: $0 [rollback]" ;;
esac

names=$(take_upload)
: > "$last"
for name in $names; do install_one "$name"; done
rm -rf "$stage"
rm -f "$incoming"/*
systemctl restart railradius
if healthy; then
    say "healthy; the replaced files are kept as .prev (undo: sudo railradius-deploy-swap rollback)"
else
    say "not healthy within ${health_timeout} s; rolling back"
    restore
    exit 1
fi
