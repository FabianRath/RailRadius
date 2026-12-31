#!/usr/bin/env bash
# Deploys to the live server in one command (#182): builds what is asked for, uploads it with a checksum file and runs
# the server's swap script (scripts/deploy-swap.sh), which keeps the replaced files as .prev, restarts the app, waits
# for /api/health and rolls back by itself if it does not come up.
#   scripts/deploy.sh jar        the backend, built with its tests, and the search engine's Linux library (#273),
#                                which the tests workflow on GitHub built for the released commit, or for dev's with
#                                the same files (needs gh)
#   scripts/deploy.sh frontend   frontend/ as tracked in git, plus the browser engine built into frontend/engine/,
#                                its text, engine and binary files also in Brotli (.br, #476)
#   scripts/deploy.sh data       backend/data/: rail-tracks.bin, rail-tiles.pmtiles, untimed-lines.json,
#                                station-names.json and build info, water-mask.bin (scripts/water-mask.mjs) and
#                                graph-layout.tsv.gz (scripts/graph-layout.mjs)
#   scripts/deploy.sh store      backend/data/gtfs-store.bin and its build info. Only with a jar that reads another
#                                format: the server builds a newer store every week (docs/HOSTING.md, Data refresh)
#   scripts/deploy.sh all        all four; several can be named, e.g. jar frontend
#   scripts/deploy.sh status     deploys nothing: compares each data file here with the server's (checksum, build
#                                info), as the code's version says nothing about the data the server runs on, and
#                                names the server's scripts and units that differ, which no deploy brings (not
#                                railradius.service, which holds the domain)
# Code (jar, frontend) is deployed only from a clean checkout of origin/main, the released state: run it from a
# detached worktree of origin/main (docs/HOSTING.md, Releasing). Data comes from backend/data/ and has no such check.
# Undo the last deploy: ssh <host> sudo railradius-deploy-swap rollback
# RAILRADIUS_DATA_DIR: an absolute path to take the data from in place of backend/data, e.g. the main checkout's
# for status and data from that worktree.
# RAILRADIUS_DEPLOY_HOST: the SSH host (default: railradius, an alias in ~/.ssh/config). The server needs the swap
# script and its sudo rule from scripts/provision.sh.
set -euo pipefail
cd "$(dirname "$0")/.."

host=${RAILRADIUS_DEPLOY_HOST:-railradius}
incoming=/var/lib/railradius-deploy/incoming
swap=/usr/local/sbin/railradius-deploy-swap
served=/opt/railradius/data
data=${RAILRADIUS_DATA_DIR:-backend/data}
map_files="rail-tracks.bin rail-tiles.pmtiles untimed-lines.json station-names.json water-mask.bin graph-layout.tsv.gz"
data_files="gtfs-store.bin $map_files"
# What provision.sh installs from the repo as it is and every user can read, as <file here>:<file on the server>
installed="scripts/deploy-swap.sh:$swap
    scripts/server-refresh.sh:/usr/local/sbin/railradius-refresh
    scripts/data-refresh.sh:/opt/railradius/data-refresh.sh
    scripts/lib/work-lock.sh:/opt/railradius/lib/work-lock.sh
    scripts/send-mail.sh:/opt/railradius/send-mail.sh
    scripts/crash-mail.sh:/opt/railradius/crash-mail.sh
    deploy/railradius-refresh.service:/etc/systemd/system/railradius-refresh.service
    deploy/railradius-refresh.timer:/etc/systemd/system/railradius-refresh.timer
    deploy/journald.conf:/etc/systemd/journald.conf.d/railradius.conf
    deploy/sshd.conf:/etc/ssh/sshd_config.d/10-railradius.conf"

say() { echo "deploy: $*"; }
die() { echo "deploy: $*" >&2; exit 1; }

# Run here and on the server alike: "<file> <sha256 or missing> <build info on one line>", tab-separated, per file
describe='cd "$1" && shift && for f; do
    sum=missing; [[ -f $f ]] && sum=$(sha256sum < "$f" | cut -c1-64)
    printf "%s\t%s\t%s\n" "$f" "$sum" "$(tr -d "\n" 2>/dev/null < "$f.build.json")"
done'

built_at() { sed -nE 's/.*"builtAt" *: *"([^"]*)".*/\1/p' <<< "$1"; }
inputs() { sed -nE 's/.*"inputs" *: *\[([^]]*)\].*/\1/p' <<< "$1" | tr -d '" ' | tr ',' '\n' | sort; }
version() { [[ $1 == missing ]] && echo missing || echo "${2:+built }${2:-no build info}, sha256 ${1:0:12}"; }
inputs_only() {
    local only
    only=$(comm -23 <(inputs "$2") <(inputs "$3") | paste -sd' ')
    [[ -z "$only" ]] || echo "  inputs only $1: $only"
}

data_status() {
    local here there name sum info server_sum server_info pair file files=()
    for pair in $installed; do files+=("${pair#*:}"); done
    # shellcheck disable=SC2086
    here=$(bash -c "$describe" _ "$data" $data_files)
    # One connection, as the firewall limits how many it takes in a row; one string, which Git Bash leaves alone where
    # it would turn a lone /opt/... argument into a Windows path
    # shellcheck disable=SC2086
    there=$(ssh "$host" "bash -s -- $served $data_files ${files[*]}" <<< "$describe") \
        || die "could not read the files on $host"
    while IFS=$'\t' read -r name sum info; do
        IFS=$'\t' read -r _ server_sum server_info < <(grep -F "$name"$'\t' <<< "$there")
        if [[ $sum == "$server_sum" && $sum != missing ]]; then
            say "$name: same"
            continue
        fi
        say "$name: DIFFERS"
        echo "  here:   $(version "$sum" "$(built_at "$info")")"
        echo "  server: $(version "$server_sum" "$(built_at "$server_info")")"
        [[ -n "$info" && -n "$server_info" ]] || continue
        inputs_only here "$info" "$server_info"
        inputs_only "on the server" "$server_info" "$info"
    done <<< "$here"
    for pair in $installed; do
        name=${pair%:*} file=${pair#*:}
        grep -qF "$file"$'\t'"$(sha256sum < "$name" | cut -c1-64)"$'\t' <<< "$there" \
            || say "$file: DIFFERS from $name here; rerun provision.sh (docs/HOSTING.md, Releasing 4)"
    done
}

if [[ "${1:-}" == status ]]; then
    (( $# == 1 )) || die "status takes nothing else"
    data_status
    exit
fi

jar=false frontend=false files=""
(( $# )) || die "usage: $0 jar|frontend|data|store|all ... or $0 status"
for what in "$@"; do
    case "$what" in
        jar) jar=true ;;
        frontend) frontend=true ;;
        data) files+=" $map_files" ;;
        store) files+=" gtfs-store.bin" ;;
        all) jar=true frontend=true files=$data_files ;;
        *) die "unknown: $what (jar, frontend, data, store or all)" ;;
    esac
done

# Everything a build reads; also untracked files, which would be built in
code_clean() {
    [[ -z "$(git status --porcelain -- backend/src backend/pom.xml frontend engine scripts/engine.sh \
        scripts/brotli.mjs)" ]]
}

if $jar || $frontend; then
    git fetch -q origin main || die "could not fetch origin/main"
    released=$(git rev-parse origin/main)
    [[ $(git rev-parse HEAD) == "$released" ]] \
        || die "HEAD is not origin/main; deploy code only from main as released, from a worktree of origin/main"
    code_clean || die "uncommitted changes in the code"
fi

out=$(mktemp -d)
page_copy=$(mktemp -d)
trap 'rm -rf "$out" "$page_copy"' EXIT

# Rail tiles, track network, lines without timetable and station names share their file names with the dev area's; build info tells them apart
not_dev_area() {
    local info=$data/$1.build.json
    [[ -f "$info" ]] || die "$data/$1 has no build info, so it can't be told from the dev area's; build it again"
    # With the dot, as Planetiler's jar is among the tiles' inputs too
    grep -qE '"(europe|planet)\.' "$info" \
        || die "$data/$1 is built for the dev area, not the world: RAIL_TILES_WORK=... scripts/${2}.sh world"
}

if [[ -n "$files" ]]; then
    if [[ "$files" == *rail-tiles* ]]; then
        not_dev_area rail-tiles.pmtiles rail-tiles
        not_dev_area rail-tracks.bin rail-tracks
        not_dev_area untimed-lines.json rail-tiles
        not_dev_area station-names.json station-names
    fi
    for name in $files; do
        [[ -f "$data/$name" ]] || die "$data/$name is missing"
        cp "$data/$name" "$out/"
        [[ ! -f "$data/$name.build.json" ]] || cp "$data/$name.build.json" "$out/"
    done
    say "data: $(cd "$out" && ls | tr '\n' ' ')"
fi

# The backend's tests search with the engine's library for this machine, and the browser engine is checked against
# them (#273)
if $jar || $frontend; then
    say "building the search engine"
    scripts/engine.sh build
fi

if $jar; then
    say "building the jar with its tests"
    mvn -q -f backend/pom.xml clean package
    jars=(backend/target/railradius-backend-*.jar)
    (( ${#jars[@]} == 1 )) && [[ -f "${jars[0]}" ]] || die "expected one jar in backend/target, found: ${jars[*]}"
    cp "${jars[0]}" "$out/railradius.jar"
    # A release merges dev as it is, so the same files have passed on dev already: no wait for main's own run (#427)
    for tested in $(git rev-parse -q --verify "$released^2") "$released"; do
        [[ $(git rev-parse "$tested^{tree}") == $(git rev-parse "$released^{tree}") ]] || continue
        run_id=$(gh run list --workflow tests.yml --commit "$tested" --event push --status success --limit 1 \
            --json databaseId --jq '.[0].databaseId')
        [[ -z "$run_id" || "$run_id" == null ]] || break
    done
    [[ -n "$run_id" && "$run_id" != null ]] \
        || die "no passed tests run of $released on GitHub, whose engine library the server needs; wait for it"
    say "taking the search engine from the tests of $tested on GitHub"
    gh run download "$run_id" --name engine-linux-x86_64 --dir "$out" \
        || die "could not download the engine library of run $run_id; after 90 days, run the tests workflow again"
    [[ -f "$out/librailradius_engine.so" ]] || die "run $run_id has no engine library"
fi

if $frontend; then
    # The browser engine checks itself against the backend's results, so the backend's tests run first
    $jar || { say "testing the backend for the browser engine"; mvn -q -f backend/pom.xml test; }
    say "checking the browser engine"
    scripts/engine.sh check
    page=$(git ls-files frontend | grep -v '^frontend/test/' | sed 's|^frontend/||')
    # The .br files are made from a copy that is packed with them, so none can be older than its file, and none ever
    # lies in frontend/. The server replaces the whole folder, and a rollback brings the whole old one back
    # shellcheck disable=SC2086
    tar -cf - -C frontend $page engine | tar -xf - -C "$page_copy"
    node scripts/brotli.mjs "$page_copy"
    # shellcheck disable=SC2046
    tar -cf "$out/frontend.tar" -C "$page_copy" $(ls -A "$page_copy")
fi

# The code was clean before the build, so this says that a source was saved during it
if { $jar || $frontend; } && ! code_clean; then
    say "WARNING: uncommitted changes in the code; deploying the working tree of $(git rev-parse --short HEAD)"
fi
(cd "$out" && files=(*) && sha256sum -- "${files[@]}" > SHA256SUMS)
say "uploading to $host"
ssh "$host" "rm -f $incoming/*"
scp -q "$out"/* "$host:$incoming/"
ssh "$host" "sudo -n $swap"
