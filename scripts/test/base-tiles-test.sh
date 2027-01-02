#!/usr/bin/env bash
# Checks scripts/base-tiles.sh (#479) with Planetiler and osmium stubbed out: that it stops before the first long step
# when something is missing, goes on where it stopped, and puts the world's file in place only when every area is there.
# The joining of the parts and the hole check have their own tests (base-tiles-join-test.mjs). Needs Node. With Java 25
# and the Planetiler jar a build has downloaded, it also checks that joining water keeps its islands, and the German names.
# Usage: scripts/test/base-tiles-test.sh
source "$(dirname "$0")/lib.sh"
command -v node > /dev/null || fail "Node is needed"

# A copy of the scripts, so that nothing is written into this checkout's backend/data
repo=$dir/repo work=$dir/work sources=$dir/sources bin=$dir/bin calls=$dir/calls
mkdir -p "$repo/scripts" "$work" "$sources" "$bin"
cp -r scripts/base-tiles.sh scripts/base-tiles scripts/lib "$repo/scripts/"
printf 'west 0 31 0 63\neast 32 63 0 63\n' > "$dir/areas.txt"
touch "$work/planetiler-0.10.2.jar"

# Planetiler: writes a tile file with one tile of land, or fails for the area $FAIL names
cat > "$dir/planetiler.mjs" <<'JS'
import { pathToFileURL } from 'node:url';
import zlib from 'node:zlib';
const [repo, ...args] = process.argv.slice(2);
const load = file => import(pathToFileURL(`${repo}/scripts/${file}`).href);
const { Writer, tileId } = await load('base-tiles/pmtiles.mjs');
const value = name => args.find(a => a.startsWith(`--${name}=`)).split('=')[1];
const zoom = args.some(a => a.startsWith('--minzoom=')) ? 6 : 0;
const writer = new Writer(value('out'));
// A layer named river_pond and nothing else: land
const land = Buffer.from([26, 12, 10, 10, ...Buffer.from('river_pond')]);
writer.add(tileId(zoom, 0, 0), 1, writer.store(zlib.gzipSync(land)));
writer.finish({ minZoom: zoom, maxZoom: zoom, bounds: [-180, -85, 180, 85], metadata: {} });
JS
native() { cygpath -m "$1" 2> /dev/null || echo "$1"; }
stub java "[[ \$1 != -version ]] || { echo \"openjdk version \\\"\${JAVA_VERSION:-25.0.4}\\\"\" >&2; exit 0; }
[[ -z \"\${FAIL:-}\" || \"\$*\" != *\"/\$FAIL.part.pmtiles\"* ]] || { echo ' ERR out of memory'; exit 1; }
'$(command -v node)' '$(native "$dir/planetiler.mjs")' '$(native "$repo")' \"\$@\""
stub osmium 'for a; do [[ $a != --output=* ]] || echo extract > "${a#--output=}"; done'

# A disk and a memory with room to spare, and then without
free_disk() { stub df "echo header; echo 'disk 0 0 $(($1 * 1048576)) 0% /'"; }
free_disk 500
echo 'MemAvailable: 8000000 kB' > "$dir/meminfo"

# run <argument>...: the copied script with the stubs; its output in $dir/out
run() {
  BASE_TILES_MEMINFO="$dir/meminfo" BASE_TILES_AREAS=$(native "$dir/areas.txt") RAIL_TILES_WORK=$(native "$work") PATH="$bin:$PATH" \
    bash "$repo/scripts/base-tiles.sh" "$@" > "$dir/out" 2>&1
}
says() { grep -q "$1" "$dir/out" || fail "does not say '$1':"$'\n'"$(cat "$dir/out")"; }
log=$work/base-tiles/base-tiles.log
built() { grep -c 'BaseMapTiles.java' "$calls" 2> /dev/null || true; }

! run world --sources "$sources" || fail "went on without the extract"
says "planet.base.osm.pbf is missing"
echo extract > "$sources/planet.base.osm.pbf"
! run world --sources "$sources" || fail "went on without Natural Earth"
says "natural_earth_vector.sqlite.zip is missing"
touch "$sources/natural_earth_vector.sqlite.zip"
! run world --sources "$sources" || fail "went on without the sea polygons"
says "water-polygons-split-3857.zip is missing"
touch "$sources/water-polygons-split-3857.zip"
! run world --sources "$sources" || fail "went on without the cities' names"
says "station-names.json is missing"
mkdir -p "$repo/backend/data"
echo '{}' > "$repo/backend/data/station-names.json"
! JAVA_VERSION=21.0.1 run world --sources "$sources" || fail "went on with Java 21"
says "STOPPED before the build began: Java 25 is needed"
free_disk 46
! run world --sources "$sources" || fail "went on with a full disk"
says "has 46 GB free, 80 GB are needed"
free_disk 500
echo 'MemAvailable: 900000 kB' > "$dir/meminfo"
! run world --sources "$sources" || fail "went on without memory"
says "878 MB of memory are free"
echo 'MemAvailable: 8000000 kB' > "$dir/meminfo"
[[ "$(built)" == 0 ]] || fail "began to build before everything was checked"
before=$(ls -l --time-style=full-iso "$sources")

# The second area fails: the first is kept, and the same command builds only what is left
! FAIL=east run world --sources "$sources" || fail "went on although an area failed"
says "Planetiler failed"
says "STOPPED during area 2 of 2, east"
[[ ! -e "$repo/backend/data/base-tiles.pmtiles" ]] || fail "a file without all areas was put in place"
[[ "$(built)" == 3 ]] || fail "not the low zoom levels and two areas: $(built)"
run world --sources "$sources" || fail "did not go on: $(cat "$dir/out")"
says "Area 1 of 2, west: built before"
says "No holes"
says "DONE in"
[[ "$(built)" == 4 ]] || fail "built a finished part again: $(built)"
[[ -s "$repo/backend/data/base-tiles.pmtiles" && -s "$repo/backend/data/base-tiles.pmtiles.build.json" ]] \
  || fail "no world file"
[[ ! -e "$work/base-tiles/areas" ]] || fail "the areas' files were not removed"
grep -q 'STOPPED during area 2 of 2' "$log" && grep -q 'DONE in' "$log" || fail "the log misses the run: $(cat "$log")"
[[ "$(ls -l --time-style=full-iso "$sources")" == "$before" ]] || fail "changed the sources folder"
run world --sources "$sources" || fail "a second run failed: $(cat "$dir/out")"
says "is built from this extract already"

run small --sources "$sources" || fail "small failed: $(cat "$dir/out")"
cp "$repo/backend/data/base-tiles-small.pmtiles" "$dir/small"
run small --sources "$sources" || fail "small failed again: $(cat "$dir/out")"
cmp -s "$repo/backend/data/base-tiles-small.pmtiles" "$dir/small" || fail "the small file differs on a second build"
# In the Java of the profile, which needs Planetiler itself: skipped where no build has fetched it, as in CI
jar=${RAIL_TILES_WORK:-backend/data/osm-rail}/planetiler-0.10.2.jar
if [[ -f "$jar" ]] && java -version 2>&1 | grep -q 'version "25'; then
  jar=$(native "$jar") classes=$(native "$dir/classes") between=:
  [[ "$jar" != ?:* ]] || between=';'
  javac -nowarn -cp "$jar" -d "$classes" scripts/base-tiles/{BaseMapTiles,EdgeCut,PlaceNames}.java \
    scripts/test/base-tiles-names.java \
    > "$dir/out" 2>&1 || fail "the profile does not compile: $(cat "$dir/out")"
  java -cp "$classes$between$jar" scripts/test/base-tiles-joined.java > "$dir/out" 2>&1 \
    || fail "the joining of water: $(cat "$dir/out")"
  java -cp "$classes$between$jar" BaseTilesNames > "$dir/out" 2>&1 \
    || fail "the names in German: $(cat "$dir/out")"
else
  echo "base-tiles: no Planetiler jar with Java 25, the joining of water and the names are not checked"
fi
echo "base-tiles: OK"
