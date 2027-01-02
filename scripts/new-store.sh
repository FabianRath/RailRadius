#!/usr/bin/env bash
# From a changed rule file, feed zip or loader to checked data in one command (#426): builds the full store from the
# zips in backend/data/gtfs/ without starting the app, tests it against the real railway (scripts/known-trains.sh), puts
# it in place of backend/data/gtfs-store.bin and brings the map files up to date (scripts/map-files.sh). A step that
# fails is named, and the old store stays in use. Else the old one is kept as gtfs-store.bin.before. A running app goes
# on with the store it has: start it again for the new one. Without an older store of the same format, facts about the
# trains that fail are only a warning: they may have failed before.
# Usage: scripts/new-store.sh [<served store>]
#   The trains are compared with the served store, e.g. backend/data/deployed/gtfs-store.bin; default: the one replaced.
# Exit code: 0 the new store is in use, 1 a step failed.
# RAIL_TILES_WORK as in scripts/rail-tiles.sh. NEW_STORE_LIMIT: how long the build may take, as timeout reads it.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib/backend-jar.sh
DATA=backend/data
STORE=$DATA/gtfs-store.bin
# Beside the store, so that each file is moved into place in one step
NEW=$DATA/new-store
# The table of moved stations fits one store only, so the old one's makes way with it; it is made of the merged ones
STORE_FILES="gtfs-store.bin gtfs-store.bin.build.json gtfs-store-sanity.json moved-stations.tsv merged-stations.tsv"
# As start.bat gives the app for a load of all feeds
HEAP=5g
# A build of all feeds takes about half a minute, more on a cold disk
BUILD_LIMIT=${NEW_STORE_LIMIT:-15m}

say() { echo "new-store: $*"; }
die() { echo "new-store: $*" >&2; exit 1; }

# move_store <from> <suffix there> <to> <suffix there>: the store with its build info and report, those that are there
move_store() {
  local file
  for file in $STORE_FILES; do
    [[ ! -f "$1/$file$2" ]] || mv "$1/$file$2" "$3/$file$4"
  done
}

[[ $# -le 1 ]] || die "usage: $0 [<served store>]"
served=${1:-$STORE}
[[ $# == 0 || -f "$served" ]] || die "no store at $served"
ls "$DATA"/gtfs/*.zip > /dev/null 2>&1 || die "no zips in $DATA/gtfs"
hold_lock "$DATA/new-store.lock"
jar=$(backend_jar)
rm -rf "$NEW"
mkdir "$NEW"

say "building the store"
code=0
JAVA_LIMIT=$BUILD_LIMIT java_tool "$jar" DataRefresh \
  "-Xmx$HEAP -XX:+ExitOnOutOfMemoryError -XX:+UseCompactObjectHeaders --enable-native-access=ALL-UNNAMED" build \
  "--railradius.gtfs.directory=$DATA/gtfs" "--railradius.gtfs.store-file=$NEW/gtfs-store.bin" \
  --railradius.gtfs.keep-parsed-feeds=true "--railradius.search.engine-dir=engine/target/release" \
  "--railradius.refresh.directory=$NEW" "--railradius.refresh.served-store=$STORE" \
  "--railradius.refresh.command=$0" > "$NEW/build.log" 2>&1 || code=$?
# timeout's own exit code
(( code != 124 )) \
  || die "the build took longer than $BUILD_LIMIT and was ended, see $NEW/build.log; the old store stays"
if (( code != 0 )); then
  grep -aE 'ERROR|OutOfMemory' "$NEW/build.log" | tail -n 5 >&2 || true
  die "the build failed, see $NEW/build.log; the old store stays"
fi

say "checking the trains"
[[ -f "$served" ]] || served=
uncompared=
if ! JAR=$jar scripts/known-trains.sh "$NEW/gtfs-store.bin" ${served:+"$served"} | tee "$NEW/known-trains.log"; then
  # Without a store to compare with, known gaps of the timetables fail too, and the app can't use the old one either
  [[ -z "$served" ]] || grep -q '^NOT COMPARED' "$NEW/known-trains.log" \
    || die "the new store failed the check of the trains; the old one stays, the new one is in $NEW"
  uncompared=" WITHOUT a comparison of its trains, as no older store could be read: look at the failed facts above"
fi

move_store "$DATA" "" "$DATA" .before
move_store "$NEW" "" "$DATA" ""
say "building the map files"
if ! scripts/map-files.sh world; then
  # The map files that depend on the store come last, so those in place are still the old store's
  move_store "$DATA" "" "$NEW" ""
  move_store "$DATA" .before "$DATA" ""
  die "the map files failed; the old store is back, the new one is in $NEW"
fi
rm -rf "$NEW"
say "done: the new store is in use$uncompared"
