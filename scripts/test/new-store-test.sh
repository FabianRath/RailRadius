#!/usr/bin/env bash
# Checks scripts/new-store.sh (#426) in a copy of the repo's layout with stand-ins for java, the check of the trains and
# the map files: a new store is in use only once its trains are checked and the map files are built; if a step fails or
# the build hangs, the old one is, with its build info and report, and the step is named.
# Usage: scripts/test/new-store-test.sh
source "$(dirname "$0")/lib.sh"
repo=$dir/repo
bin=$dir/bin
calls=$dir/calls
data=$repo/backend/data
mkdir -p "$repo/scripts/lib" "$repo/backend/src/main" "$data/gtfs" "$bin"
cp scripts/new-store.sh "$repo/scripts/"
cp scripts/lib/{backend-jar,work-lock}.sh "$repo/scripts/lib/"
touch "$repo/backend/pom.xml" "$data/gtfs/gtfs_a.zip"

stub mvn 'mkdir -p backend/target; echo jar > backend/target/railradius-backend-1.jar'
# The build writes the store its arguments name. BUILD=fail ends it with an error, BUILD=hang never
stub java 'case "${BUILD:-}" in fail) echo "ERROR no feeds"; exit 1 ;; hang) exec sleep 60 ;; esac
for arg; do [[ $arg != --railradius.gtfs.store-file=* ]] || store=${arg#*=}; done
echo new > "$store"; echo "new info" > "$store.build.json"; echo "new report" > "${store%.bin}-sanity.json"'
stub "$repo/scripts/known-trains.sh" 'echo "checks $(cat "$1") against $(cat "${2:-/dev/null}")" >> "'"$calls"'"
[[ -z "${UNREADABLE:-}" ]] || echo "NOT COMPARED: $2"
[[ -z "${TRAINS_FAIL:-}" ]]'
stub "$repo/scripts/map-files.sh" 'echo "maps of $(cat backend/data/gtfs-store.bin)" >> "'"$calls"'"
[[ -z "${MAPS_FAIL:-}" ]]'

old_store() {
  rm -rf "$data"/gtfs-store* "$data/new-store"
  echo old > "$data/gtfs-store.bin"
  echo 'old info' > "$data/gtfs-store.bin.build.json"
  echo 'old report' > "$data/gtfs-store-sanity.json"
  echo 'old ids' > "$data/moved-stations.tsv"
}
run() { # run <expected exit code> [argument]...
  local expected=$1 code=0
  shift
  : > "$calls"
  (cd "$repo" && PATH="$bin:$PATH" scripts/new-store.sh "$@") > "$dir/out" 2>&1 || code=$?
  [[ $code == "$expected" ]] || { cat "$dir/out" >&2; fail "exit code $code instead of $expected"; }
  [[ ! -e "$data/new-store.lock" ]] || fail "lock left behind"
}
# in_use <old|new> [<suffix>]: whose store, build info and report are there
in_use() {
  local store=$data/gtfs-store
  [[ "$(cat "$store.bin${2:-}" "$store.bin.build.json${2:-}" "$store-sanity.json${2:-}")" \
    == "$1"$'\n'"$1 info"$'\n'"$1 report" ]]
}
said() { grep -q "$1" "$dir/out"; }
called() { grep -qx "$1" "$calls"; }

old_store
run 0
in_use new && in_use old .before || fail "the new store is not in use, or the old one not kept"
called 'checks new against old' && called 'maps of new' || fail "not checked, or no map files: $(cat "$calls")"
[[ ! -e "$data/new-store" ]] || fail "build folder left behind"
# The old store's table of moved stations doesn't fit the new one
[[ ! -e "$data/moved-stations.tsv" && -e "$data/moved-stations.tsv.before" ]] || fail "the old table is still in use"
echo served > "$dir/served.bin"
run 0 "$dir/served.bin"
called 'checks new against served' || fail "not compared with the served store"
run 1 "$dir/nothing.bin"

old_store
BUILD=fail run 1
in_use old && said 'the build failed' && said 'ERROR no feeds' || fail "a failed build: $(cat "$dir/out")"
! called '.*(checks|maps).*' || fail "went on after a failed build"
BUILD=hang NEW_STORE_LIMIT=1 run 1
in_use old && said 'took longer than 1' || fail "a build that hangs: $(cat "$dir/out")"

TRAINS_FAIL=1 run 1
in_use old && said 'check of the trains' || fail "a broken train: $(cat "$dir/out")"
[[ $(cat "$data/new-store/gtfs-store.bin") == new ]] || fail "the store with the broken train is gone"
! grep -q '^maps' "$calls" || fail "map files built for a store that is not used"

MAPS_FAIL=1 run 1
in_use old && said 'map files failed' || fail "failed map files: $(cat "$dir/out")"
[[ $(cat "$data/new-store/gtfs-store.bin") == new && ! -e "$data/gtfs-store.bin.before" ]] \
  || fail "the new store is gone after failed map files, or the old one is there twice"

# The first store there is, or the first of a new format: known gaps fail too, which must not keep it out for ever
UNREADABLE=1 TRAINS_FAIL=1 run 0
in_use new && in_use old .before && said 'WITHOUT a comparison' || fail "no store of a new format: $(cat "$dir/out")"
rm -f "$data"/gtfs-store*
TRAINS_FAIL=1 run 0
in_use new && called 'checks new against ' && said 'WITHOUT a comparison' || fail "no first store: $(cat "$dir/out")"
run 0
! said 'WITHOUT a comparison' || fail "warned although the trains were compared"
rm "$data/gtfs/gtfs_a.zip"
run 1
said 'no zips' || fail "no word about missing zips"
echo "new-store: all checks passed"
