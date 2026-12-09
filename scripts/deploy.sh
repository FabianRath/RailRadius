#!/usr/bin/env bash
# Deploys to the live server in one command (#182): builds what is asked for, uploads it with a checksum file and runs
# the server's swap script (scripts/deploy-swap.sh), which keeps the replaced files as .prev, restarts the app, waits
# for /api/health and rolls back by itself if it does not come up.
#   scripts/deploy.sh jar        the backend, built with its tests
#   scripts/deploy.sh frontend   frontend/ as tracked in git, plus the browser engine built into frontend/engine/
#   scripts/deploy.sh data       backend/data/: gtfs-store.bin, rail-tracks.bin, rail-tiles.pmtiles,
#                                station-names.json and build info
#   scripts/deploy.sh all        all three; several can be named, e.g. jar frontend
# Code (jar, frontend) is deployed only from a clean checkout of origin/main, the released state: run it from a
# detached worktree of origin/main (docs/HOSTING.md, Releasing). Data comes from backend/data/ and has no such check.
# Undo the last deploy: ssh <host> sudo railradius-deploy-swap rollback
# RAILRADIUS_DEPLOY_HOST: the SSH host (default: railradius, an alias in ~/.ssh/config). The server needs the swap
# script and its sudo rule from scripts/provision.sh.
set -euo pipefail
cd "$(dirname "$0")/.."

host=${RAILRADIUS_DEPLOY_HOST:-railradius}
incoming=/var/lib/railradius-deploy/incoming
swap=/usr/local/sbin/railradius-deploy-swap
data=backend/data
data_files="gtfs-store.bin rail-tracks.bin rail-tiles.pmtiles station-names.json"

say() { echo "deploy: $*"; }
die() { echo "deploy: $*" >&2; exit 1; }

jar=false frontend=false with_data=false
(( $# )) || die "usage: $0 jar|frontend|data|all ..."
for what in "$@"; do
    case "$what" in
        jar) jar=true ;;
        frontend) frontend=true ;;
        data) with_data=true ;;
        all) jar=true frontend=true with_data=true ;;
        *) die "unknown: $what (jar, frontend, data or all)" ;;
    esac
done

code_clean() { [[ -z "$(git status --porcelain --untracked-files=no -- backend/src frontend browser-engine/src)" ]]; }

released=
if $jar || $frontend; then
    git fetch -q origin main || die "could not fetch origin/main"
    released=$(git rev-parse origin/main)
    [[ $(git rev-parse HEAD) == "$released" ]]         || die "HEAD is not origin/main; deploy code only from main as released, from a worktree of origin/main"
    code_clean || die "uncommitted changes in the code"
fi

out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT

# Rail tiles, track network and station names share their file names with the dev area's; build info tells them apart
not_dev_area() {
    local info=$data/$1.build.json
    [[ -f "$info" ]] || die "$data/$1 has no build info, so it can't be told from the dev area's; build it again"
    grep -qE '"(europe|planet)' "$info" \
        || die "$data/$1 is built for the dev area, not the world: RAIL_TILES_WORK=... scripts/${2}.sh world"
}

if $with_data; then
    not_dev_area rail-tiles.pmtiles rail-tiles
    not_dev_area rail-tracks.bin rail-tracks
    not_dev_area station-names.json station-names
    for name in $data_files; do
        [[ -f "$data/$name" ]] || die "$data/$name is missing"
        cp "$data/$name" "$out/"
        [[ ! -f "$data/$name.build.json" ]] || cp "$data/$name.build.json" "$out/"
    done
    say "data: $(cd "$out" && ls | tr '\n' ' ')"
fi

if $jar; then
    say "building the jar with its tests"
    mvn -q -f backend/pom.xml clean package
    jars=(backend/target/railradius-backend-*.jar)
    (( ${#jars[@]} == 1 )) && [[ -f "${jars[0]}" ]] || die "expected one jar in backend/target, found: ${jars[*]}"
    cp "${jars[0]}" "$out/railradius.jar"
fi

if $frontend; then
    # The browser engine checks itself against the backend's results, so the backend's tests run first
    $jar || { say "testing the backend for the browser engine"; mvn -q -f backend/pom.xml test; }
    say "building the browser engine"
    mvn -q -f browser-engine/pom.xml verify
    files=$(git ls-files frontend | grep -v '^frontend/test/' | sed 's|^frontend/||')
    # shellcheck disable=SC2086
    tar -cf "$out/frontend.tar" -C frontend $files engine
fi

[[ -z "$(git status --porcelain --untracked-files=no -- backend/src frontend browser-engine/src)" ]] \
    || say "WARNING: uncommitted changes in the code; deploying the working tree of $(git rev-parse --short HEAD)"
(cd "$out" && files=(*) && sha256sum -- "${files[@]}" > SHA256SUMS)
say "uploading to $host"
ssh "$host" "rm -f $incoming/*"
scp -q "$out"/* "$host:$incoming/"
ssh "$host" "sudo -n $swap"
