#!/usr/bin/env bash
# Builds the base map's tiles (#479): water, ice, rivers, borders and the places' names, from zoom 0 to 14.
# - no argument: the dev area (Austria, Hungary, Slovakia) into backend/data/base-tiles.pmtiles, from its Geofabrik
#   extracts, downloaded when missing.
# - world: the whole world into the same file. This takes a night. It is built area by area (scripts/base-tiles/
#   areas.txt): what is finished is kept, and the same command goes on where it stopped. The file is put in place only
#   when every area is there and no tile of the sea is missing.
# - small: the world to zoom 5 (about 3 MB) into backend/data/base-tiles-small.pmtiles. From the same extract it comes
#   out byte for byte the same.
# world and small need planet.base.osm.pbf, about 12 GB (scripts/rail-extract.sh writes it from planet.osm.pbf),
# Planetiler's sea polygons and Natural Earth. --sources names the folder that has them; without it that is the work dir
# of the map scripts (RAIL_TILES_WORK, default backend/data/osm-rail/), where what is missing is downloaded. With
# --sources nothing is downloaded and nothing in that folder is changed but the extract, when a planet.osm.pbf beside it
# is newer. Intermediate files and the log go into <work dir>/base-tiles/.
# All need backend/data/station-names.json (scripts/station-names.sh), which has the cities' German names (#572).
# --only <area>,... (world) builds just these areas and stops.
# Needs Java 25, Node, osmium-tool and, to write the extract, Maven.
# Usage: scripts/base-tiles.sh [world|small] [--sources <folder>] [--only <area>,...]
set -euo pipefail
# The computer stays usable through a night's build: what this starts inherits the low priority
[[ -n "${BASE_TILES_NICED:-}" ]] || BASE_TILES_NICED=1 exec nice -n 10 bash "$0" "$@"
caller=$PWD
cd "$(dirname "$0")/.."
source scripts/lib/backend-jar.sh

PLANETILER_VERSION=0.10.2
WATER_URL=https://osmdata.openstreetmap.de/download/water-polygons-split-3857.zip
NATURAL_EARTH_URL=https://dev.maptiler.download/geodata/omt/natural_earth_vector.sqlite.zip
PLANET_URL=https://planet.openstreetmap.org/pbf/planet-latest.osm.pbf
# Planetiler's: measured for an area of 130 million nodes
HEAP=2g
# Each more than the build was seen to take
WORLD_DISK_GB=80
OTHER_DISK_GB=5
WORLD_MEMORY_MB=3500
OTHER_MEMORY_MB=2500
LOW_ZOOM=5
# A bug in the profile would log every feature of the planet
MAX_PLANETILER_ERRORS=50
WARM_SECONDS=60
AREAS=${BASE_TILES_AREAS:-scripts/base-tiles/areas.txt}
OUT=backend/data/base-tiles.pmtiles
SMALL=backend/data/base-tiles-small.pmtiles
# The cities' names in the page's other languages
NAMES=backend/data/station-names.json

usage() { echo "Usage: scripts/base-tiles.sh [world|small] [--sources <folder>] [--only <area>,...]" >&2; exit 2; }
kind=dev
sources=""
only=""
while (( $# )); do
  case "$1" in
    world | small) kind=$1; shift ;;
    --sources) sources=${2:?--sources needs a folder}; shift 2 ;;
    --only) only=${2:?--only needs area names}; shift 2 ;;
    *) usage ;;
  esac
done
[[ -z "$only" || "$kind" == world ]] || usage
if [[ -n "$sources" ]]; then
  # As Git Bash writes paths, also for one with a drive letter and backslashes
  sources=$(cygpath -u "$sources" 2> /dev/null || echo "$sources")
  [[ "$sources" == /* ]] || sources=$caller/$sources
fi

dir=$WORK/base-tiles
mkdir -p "$dir"
LOG=$dir/base-tiles.log
jar=$WORK/planetiler-$PLANETILER_VERSION.jar

say() { printf '%s  %s\n' "$(date '+%F %T')" "$*" | tee -a "$LOG"; }
stop() { say "STOPPED before the build began: $*"; finished=1; exit 1; }

hold_lock "$dir/.lock"
current="the checks"
finished=""
# Planetiler's process, which an interrupt of this script does not reach by itself
running=""
ended() {
  local status=$?
  [[ -z "$running" ]] || kill "$running" 2> /dev/null || true
  [[ -n "$finished" ]] || say "STOPPED during $current (exit $status). What is finished is kept: run the same command" \
    "again to go on. The last lines above say why."
  rm -f "$dir/.lock"
}
trap ended EXIT
trap 'say "Interrupted"; exit 130' INT TERM

# ---- Everything is checked before the first long step

require() { command -v "$1" > /dev/null || stop "$1 is not on the PATH ($2)"; }
require java "Java 25"
require node "Node.js"
require osmium "osmium-tool"
java_version=$(java -version 2>&1 | sed -nE 's/.* version "([0-9]+).*/\1/p' | head -n 1)
(( ${java_version:-0} >= 25 )) || stop "Java 25 is needed, the one on the PATH is ${java_version:-unknown}"

extract=""
if [[ "$kind" != dev ]]; then
  from=${sources:-$WORK}
  [[ -d "$from" ]] || stop "there is no folder $from"
  extract=$from/planet.base.osm.pbf
  water=$from/water-polygons-split-3857.zip
  natural_earth=$from/natural_earth_vector.sqlite.zip
  if [[ -n "$sources" ]]; then
    [[ -f "$extract" || -f "$from/planet.osm.pbf" ]] || stop "$extract is missing, and no planet.osm.pbf beside it"
    [[ -f "$natural_earth" ]] || stop "$natural_earth is missing"
    [[ -f "$water" ]] || stop "$water is missing"
  fi
  [[ -f "$from/planet.osm.pbf" ]] && require mvn "Maven"
else
  water=$WORK/water-polygons-split-3857.zip
  natural_earth=$WORK/natural_earth_vector.sqlite.zip
  require mvn "Maven"
fi

[[ -f "$NAMES" ]] || stop "$NAMES is missing, which scripts/station-names.sh writes"

disk_gb=$OTHER_DISK_GB memory_mb=$OTHER_MEMORY_MB
if [[ "$kind" == world ]]; then disk_gb=$WORLD_DISK_GB memory_mb=$WORLD_MEMORY_MB; fi
[[ "$kind" != small ]] || memory_mb=1000
free_gb=$(df -Pk "$dir" | awk 'NR == 2 { print int($4 / 1048576) }')
# What an earlier run has built counts as free: it is not built again
used_gb=$(du -sk "$dir" | awk '{ print int($1 / 1048576) }')
(( free_gb + used_gb >= disk_gb )) || stop "the disk of $dir has $free_gb GB free, $disk_gb GB are needed"
# Git Bash has no MemAvailable; its MemFree counts the cache as free
free_mb=$(awk '/^MemAvailable:/ { a = $2 } /^MemFree:/ { f = $2 } END { print int((a ? a : f) / 1024) }' "${BASE_TILES_MEMINFO:-/proc/meminfo}")
(( free_mb >= memory_mb )) || stop "$free_mb MB of memory are free, $memory_mb MB are needed: close other programs"

current="the downloads"
fetch "https://github.com/onthegomap/planetiler/releases/download/v$PLANETILER_VERSION/planetiler.jar" "$jar"
fetch "$NATURAL_EARTH_URL" "$natural_earth"
[[ "$kind" == small ]] || fetch "$WATER_URL" "$water"
if [[ "$kind" != dev && -z "$sources" && ! -f "$extract" ]]; then
  fetch "$PLANET_URL" "$WORK/planet.osm.pbf"
fi

# ---- The steps

# up_to_date <file> <what it is made from>: whether the file is there and was made from this
up_to_date() { [[ -f "$1" && "$(cat "$1.from" 2> /dev/null)" == "$2" ]]; }
minutes_since() { echo "$(( ($(date +%s) - $1 + 30) / 60 )) min"; }
code_state() { sha256sum "$@" | cut -c1-16 | tr '\n' ' '; }
PROFILE="planetiler $PLANETILER_VERSION $(code_state scripts/base-tiles/{BaseMapTiles,EdgeCut,PlaceNames}.java "$NAMES")"

# watch <pid> <log> <tmp>: while Planetiler runs, ends it after too many errors, and reads the files it looks up at
# random into the disk's cache in one go, again and again as other things push them out: on a hard disk that takes a
# minute, one lookup after the other hours
watch() {
  local pid=$1 log=$2 tmp=$3 errors warmed=-$WARM_SECONDS
  while kill -0 "$pid" 2> /dev/null; do
    errors=$(grep -c ' ERR ' "$log" 2> /dev/null || true)
    if (( errors > MAX_PLANETILER_ERRORS )); then
      say "Planetiler logged more than $MAX_PLANETILER_ERRORS errors: ending it"
      kill "$pid"
    fi
    if (( SECONDS - warmed >= WARM_SECONDS )) && grep -q 'osm_pass2' "$log" 2> /dev/null \
      && ! grep -q 'osm_pass2\] - Finished' "$log"; then
      warmed=$SECONDS
      find "$tmp" \( -name 'node.db*' -o -name 'multipolygon.db*' \) -type f -exec cat {} + > /dev/null 2>&1 || true
    fi
    sleep 5
  done
}

# planetiler <tiles to write> <extract> <argument>...: into <tiles>.part.pmtiles first, as the name's end tells
# Planetiler the format
planetiler() {
  local out=$1 osm=$2 log=${1%.pmtiles}.log tmp=$dir/tmp status=0
  shift 2
  rm -rf "$tmp" "$out" "$out.from"
  java -Xmx$HEAP -XX:ActiveProcessorCount=3 --enable-native-access=ALL-UNNAMED -cp "$(native_path "$jar")" \
    scripts/base-tiles/BaseMapTiles.java \
    --sources="$(native_path "$(dirname "$natural_earth")")" --osm="$(native_path "$osm")" \
    --names="$NAMES" --out="$(native_path "${out%.pmtiles}.part.pmtiles")" --tmpdir="$(native_path "$tmp")" \
    --only-layers=water,waterway,landcover,boundary,place --fetch-wikidata=false --use-wikidata=false \
    --color=false --force "$@" > "$log" 2>&1 &
  running=$!
  watch "$running" "$log" "$tmp"
  wait "$running" || status=$?
  running=""
  rm -rf "$tmp"
  if (( status )); then
    say "Planetiler failed (exit $status), its log $log ends with:"
    tail -n 15 "$log" | tee -a "$LOG"
    exit 1
  fi
  mv "${out%.pmtiles}.part.pmtiles" "$out"
}

# join_tiles <out> <low.pmtiles> <argument of join.mjs>...
join_tiles() {
  local out=$1 low=$2
  shift 2
  current="the joining and checking of $out"
  say "Joining into $out and looking for holes"
  mkdir -p "$(dirname "$out")"
  node scripts/base-tiles/join.mjs "$(native_path "$out")" "$(native_path "$low")" "$@" 2>&1 | tee -a "$LOG"
  say "$out: $(du -h "$out" | cut -f1)"
}

# The planet's base extract, written from planet.osm.pbf where that is there; otherwise the one there is is used
base_extract() {
  local planet=${extract%.base.osm.pbf}.osm.pbf
  [[ -f "$planet" ]] || return 0
  current="the read of $planet"
  say "Bringing $extract up to date from $planet"
  EXTRACT_BASE_MAP=1 scripts/rail-extract.sh "$planet" 2>&1 | tee -a "$LOG"
}

# The world's zoom levels up to 5, from the borders and places alone: the sea is Natural Earth's there
build_low() {
  local tiles=$dir/low.pmtiles borders=$dir/borders.osm.pbf made started
  made="$PROFILE | $(file_state "$extract")"
  up_to_date "$tiles" "$made" && return 0
  current="the zoom levels 0 to $LOW_ZOOM of the world"
  say "Building $current"
  started=$(date +%s)
  osmium tags-filter "$(native_path "$extract")" r/admin_level=2,3,4 r/claimed_by,disputed_by,disputed,dispute \
    n/place=country,city,town,village --overwrite --no-progress --output="$(native_path "$borders")"
  # One thread: the order of equal features, and with it the file's bytes, stays the same
  planetiler "$tiles" "$borders" --threads=1 --maxzoom=$LOW_ZOOM --bounds=-180,-85.0511,180,85.0511
  rm -f "$borders"
  echo "$made" > "$tiles.from"
  say "Zoom 0 to $LOW_ZOOM done in $(minutes_since "$started")"
}

# build_area <name> <box to cut> <box of the tiles> <count>
build_area() {
  local name=$1 cut=$2 bounds=$3 count=$4 tiles=$dir/areas/$1.pmtiles osm=$dir/areas/$1.osm.pbf made started
  made="$PROFILE | $(file_state "$extract") | $cut $bounds"
  if up_to_date "$tiles" "$made"; then
    say "Area $count, $name: built before"
    return
  fi
  current="area $count, $name"
  say "Area $count, $name: cutting it from the extract"
  started=$(date +%s)
  mkdir -p "$dir/areas"
  OSMIUM_POOL_THREADS=2 osmium extract -b "$cut" -s smart -S types=multipolygon,waterway --overwrite --no-progress \
    --output="$(native_path "$osm")" "$(native_path "$extract")"
  say "Area $count, $name: building its tiles (its own log: $dir/areas/$name.log)"
  planetiler "$tiles" "$osm" --threads=2 --minzoom=$((LOW_ZOOM + 1)) --maxzoom=14 --bounds="$bounds" \
    --nodemap-type=sortedtable
  rm -f "$osm"
  echo "$made" > "$tiles.from"
  say "Area $count, $name: done in $(minutes_since "$started"), $(du -h "$tiles" | cut -f1)"
}

build_world() {
  local made started areas name cut bounds total n=0
  base_extract
  [[ -f "$extract" ]] || stop "$extract is missing"
  areas=$(node scripts/base-tiles/areas.mjs "$AREAS")
  made="$PROFILE | $(code_state scripts/base-tiles/{join,check,pmtiles,areas}.mjs "$AREAS") | $(file_state "$extract")"
  if [[ -z "$only" ]] && up_to_date "$OUT" "$made"; then
    say "$OUT is built from this extract already"
    return
  fi
  started=$(date +%s)
  total=$(wc -l <<< "$areas")
  say "The world in $total areas, from $extract"
  build_low
  # Not on stdin, which Java or osmium might read
  while read -r -u 3 name cut bounds; do
    n=$((n + 1))
    [[ -z "$only" || ",$only," == *",$name,"* ]] || continue
    build_area "$name" "$cut" "$bounds" "$n of $total"
  done 3<<< "$areas"
  if [[ -n "$only" ]]; then
    say "Built the areas asked for: $only"
    return
  fi
  join_tiles "$OUT" "$dir/low.pmtiles" --areas "$(native_path "$AREAS")" "$(native_path "$dir/areas")" \
    --inputs "$(basename "$extract")"
  echo "$made" > "$OUT.from"
  # 15 GB that only a failed joining would need again
  rm -rf "$dir/areas" "$dir/low.pmtiles" "$dir/low.pmtiles.from"
  say "DONE in $(minutes_since "$started"): $OUT"
}

build_dev() {
  local name extracts=() bases=() input=$dir/dev.base.osm.pbf tiles=$dir/dev.pmtiles bounds
  for name in $DEV_AREA; do
    current="the extract of $name"
    fetch "https://download.geofabrik.de/europe/$name-latest.osm.pbf" "$WORK/$name.osm.pbf"
    EXTRACT_BASE_MAP=1 scripts/rail-extract.sh "$WORK/$name.osm.pbf" 2>&1 | tee -a "$LOG"
    extracts+=("$WORK/$name.osm.pbf")
    bases+=("$WORK/$name.base.osm.pbf")
  done
  bounds=$(extract_bounds "${extracts[@]}")
  current="the dev area's tiles"
  say "Building the dev area's tiles"
  osmium merge "${bases[@]}" --output-header=sorting=Type_then_ID --overwrite --output-format=pbf \
    --output="$input" --no-progress
  planetiler "$tiles" "$input" --threads=2 --maxzoom=14 --bounds="$bounds"
  rm -f "$input"
  # Its names are the countries', which scripts/deploy.sh tells from the planet's by the build info
  join_tiles "$OUT" "$tiles" --max-zoom 14 --bounds "$bounds" --inputs "$(sed 's/ /.osm.pbf,/g' <<< "$DEV_AREA").osm.pbf"
  rm -f "$tiles" "$OUT.from"
}

build_small() {
  base_extract
  [[ -f "$extract" ]] || stop "$extract is missing"
  build_low
  join_tiles "$SMALL" "$dir/low.pmtiles" --max-zoom $LOW_ZOOM --inputs "$(basename "$extract")"
}

"build_$kind"
finished=1
