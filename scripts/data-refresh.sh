#!/usr/bin/env bash
# Turns new feed downloads into a store that is safe to deploy, without anyone watching. Each step is a process of its
# own (com.railradius.service.DataRefresh in the app's jar), so it needs bash, java and the jar, no Maven or checkout.
#   scripts/data-refresh.sh feeds          daily: downloads the feeds whose server has a newer version; the zip in use
#                                          stays where the new one is worse to ride
#   scripts/data-refresh.sh build          weekly: builds a store, compares it with the served one, writes the report
#                                          and releases the store unless the comparison finds a problem
#   scripts/data-refresh.sh                both
#   scripts/data-refresh.sh accept <feed>  use a refused version anyway
#   scripts/data-refresh.sh back <feed>    use the version before again, until the publisher has a newer one
#   scripts/data-refresh.sh release        release a held store after a look at the report
#   scripts/data-refresh.sh list           only checks that the feed list can be read
# Exit code: 0 done, 1 failed, 2 held (see the report), 3 nothing new.
# "Release" makes the timetable updates that go with the store (#486), keeps the store as the newest of three in
# stores/ and puts a copy with a checksum file into outgoing/, the form scripts/deploy-swap.sh takes. A store whose
# updates can't be made is released without them. It never contacts a server.
#
# RAILRADIUS_REFRESH_DIR     zips, state, stores and reports (default backend/data/refresh; ~10 GB)
# RAILRADIUS_REFRESH_CONFIG  folder with gtfs-feeds.txt and application.yml for credentials (default backend/config)
# RAILRADIUS_JAR             the app's jar; use the served one, so the store has the format it reads
# RAILRADIUS_ENGINE_DIR      folder of the search engine's library
# RAILRADIUS_REFRESH_COMMAND what the report tells the reader to start the commands above with (default this script)
# RAILRADIUS_SERVED_STORE    the store that is served, to compare with (default: the newest in stores/)
set -euo pipefail
source "$(dirname "$0")/lib/work-lock.sh"

repo=$(cd "$(dirname "$0")/.." && pwd)
dir=${RAILRADIUS_REFRESH_DIR:-$repo/backend/data/refresh}
config=${RAILRADIUS_REFRESH_CONFIG:-$repo/backend/config}
jar=${RAILRADIUS_JAR:-$repo/backend/target/railradius-backend-0.0.1-SNAPSHOT.jar}
engine=${RAILRADIUS_ENGINE_DIR:-$repo/engine/target/release}
stores_kept=3
# Enough for a build of all feeds with two parse threads (docs/HOSTING.md); the other steps need less
heap=2g

done_code=0 failed=1 held=2 nothing_new=3

say() { echo "data-refresh: $*"; }
die() { echo "data-refresh: $*" >&2; exit $failed; }
usage() { die "usage: $0 [feeds | build | accept <feed> | back <feed> | release | list]"; }

# Java on Windows does not know Git Bash's paths
native() { if command -v cygpath > /dev/null; then cygpath -m "$1"; else echo "$1"; fi; }

step() { # step <command> [argument]...
    local home out_of_memory=()
    home=$(native "$dir")
    # Ends the step instead of letting threads wait for one that memory ran out for. Not for feeds: Java exits with 3
    # then, which means "nothing new" there
    [[ $1 == feeds ]] || out_of_memory=(-XX:+ExitOnOutOfMemoryError)
    java "-Xmx$heap" "${out_of_memory[@]}" -XX:+UseCompactObjectHeaders --enable-native-access=ALL-UNNAMED \
        -Dloader.main=com.railradius.service.DataRefresh -cp "$(native "$jar")" \
        org.springframework.boot.loader.launch.PropertiesLauncher "$@" \
        "--spring.config.additional-location=optional:file:$(native "$config")/" \
        "--railradius.feeds.registry-file=$(native "$config")/gtfs-feeds.txt" \
        "--railradius.refresh.directory=$home" "--railradius.gtfs.directory=$home/gtfs" \
        "--railradius.gtfs.store-file=$home/new/gtfs-store.bin" --railradius.gtfs.parse-threads=2 \
        "--railradius.refresh.served-store=$(native "$served")" \
        "--railradius.refresh.command=${RAILRADIUS_REFRESH_COMMAND:-scripts/data-refresh.sh}" \
        "--railradius.search.engine-dir=$(native "$engine")" >> "$dir/refresh.log" 2>&1
}

newest_store() { find "$dir/stores" -mindepth 1 -maxdepth 1 -type d | sort | sed -n '$s|$|/gtfs-store.bin|p'; }

feeds() {
    say "checking the feeds for new versions"
    step feeds "$@"
}

build() {
    local code=0
    rm -rf "$dir/new"
    mkdir "$dir/new"
    say "building the store"
    step build || die "the build failed, see $dir/refresh.log"
    say "comparing it with the served one"
    step check || code=$?
    (( code == done_code || code == held )) || die "the comparison failed, see $dir/refresh.log"
    # A store whose comparison did not end, as when it ran out of memory, must not be released by hand
    touch "$dir/new/compared"
    cp "$dir/report.txt" "$dir/reports/$(date +%F).txt"
    if (( code == held )); then
        say "HELD, see $dir/report.txt"
        return $held
    fi
    release
}

release() {
    local release out=$dir/outgoing
    [[ -s "$dir/new/gtfs-store.bin" && -f "$dir/new/compared" ]] || die "no built and compared store to release"
    say "making the timetable updates for browsers"
    # Without them browsers load the whole file again, which is no reason to keep the new timetables back
    if ! step updates; then
        say "no timetable updates, see $dir/refresh.log"
        echo "No timetable updates could be made: browsers load the whole timetable." >> "$dir/report.txt"
    fi
    # Copied aside first: outgoing/ never holds half an upload
    rm -rf "$out.part"
    mkdir "$out.part"
    # With the time it was built at, which tells a deploy whether the served jar or store is newer
    cp -p "$dir/new/gtfs-store.bin" "$dir/new/gtfs-store.bin.build.json" "$out.part/"
    local optional
    for optional in moved-stations.tsv timetable-updates.zip; do
        [[ ! -f "$dir/new/$optional" ]] || cp -p "$dir/new/$optional" "$out.part/"
    done
    (cd "$out.part" && sha256sum -- * > "$dir/SHA256SUMS" && mv "$dir/SHA256SUMS" .)
    rm -rf "$out"
    mv "$out.part" "$out"
    # For the next report's new flags: the served store has no report beside it on the server
    [[ ! -f "$dir/new/gtfs-store-sanity.json" ]] \
        || cp "$dir/new/gtfs-store-sanity.json" "$dir/released-store-sanity.json"
    release=$dir/stores/$(date +%Y-%m-%dT%H%M%S)
    mv "$dir/new" "$release"
    find "$dir/stores" -mindepth 1 -maxdepth 1 -type d | sort -r | tail -n +$(( stores_kept + 1 )) \
        | while read -r old; do rm -rf "$old"; done
    say "released $release; ready to deploy in $out, report in $dir/report.txt"
}

mkdir -p "$dir/gtfs" "$dir/stores" "$dir/reports"
# One run at a time: the timer's and one by hand would replace each other's zips
take_lock "$dir/lock" data-refresh || die "another run is going on and holds $dir/lock"
trap 'rm -f "$dir/lock"' EXIT
# Only this run's lines: feed names and counts, never a download URL
: > "$dir/refresh.log"
command -v java > /dev/null || die "java not found"
[[ -f "$jar" ]] || die "no jar at $jar"
served=${RAILRADIUS_SERVED_STORE:-$(newest_store)}
# A file that is not there before the first release
served=${served:-$dir/stores/none}

case "${1:-run}" in
    feeds) shift; feeds "$@" ;;
    build) build ;;
    run)
        code=0
        feeds || code=$?
        (( code == done_code )) || { (( code != nothing_new )) || say "nothing new"; exit $code; }
        build
        ;;
    accept|back)
        [[ $# == 2 ]] || usage
        step "$1" "$2" || die "$1 $2 failed: $(grep -oE 'Data refresh failed: .*|can.t be used: .*' \
            "$dir/refresh.log" | tail -n 1 || echo "see $dir/refresh.log")"
        say "$1 $2 done; the next run builds with it"
        ;;
    release) release ;;
    list) step list || die "$(grep -oE 'Invalid [a-z ]* of [a-z0-9.-]*|Hold for a feed .*' "$dir/refresh.log" | tail -n 1 \
        || echo "the list can't be read, see $dir/refresh.log")" ;;
    *) usage ;;
esac
