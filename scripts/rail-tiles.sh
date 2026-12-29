#!/usr/bin/env bash
# Builds the rail-only basemap tiles (#93, #98) into backend/data/rail-tiles.pmtiles (#173), which the backend serves at
# /tiles/rail/. Downloads the Geofabrik extracts and the pinned Planetiler jar into the work dir when missing (default
# backend/data/osm-rail/, gitignored; RAIL_TILES_WORK moves it to a disk with room for Europe, e.g. E:/TMP/osm-rail: on
# Windows with its drive letter, as Java reads /f/TMP as C:\f\TMP).
# Planetiler reads each extract's rail-only copy (#141, scripts/rail-extract.sh), which gives the same tiles as the
# full one in a fraction of the time. It takes one OSM file per run, so the dev area's three rail-only copies are
# first merged into one with osmium; europe is the one Europe extract, world the planet (#104, #202).
# RailTilesBuild then builds what has changed: the rail layer after a new extract, and the untimed layer after a new
# store too. That one holds the rail lines without timetable (#247): the track of the OSM train routes that no station
# of the store covers, whose stops go into backend/data/untimed-lines.json, which the network reach rides (#297). The
# dev area is checked against the dev store, Europe and the world against the full one, so build that store first. The
# layers and what they are made from are kept in the work dir. Needs Java 25, Maven and osmium-tool (for the merge and
# the bounds).
# With extracts, only the extracts and their copies are brought up to date, for scripts/map-files.sh.
# Usage: scripts/rail-tiles.sh [europe|world] [extracts]
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib/backend-jar.sh
PLANETILER_VERSION=0.10.2
[[ "${1:-}" == extracts ]] || check_area "${1:-}"
OUT=backend/data/rail-tiles.pmtiles
JAR="$WORK/planetiler-$PLANETILER_VERSION.jar"
if [[ "${1:-}" == europe ]]; then
  EXTRACTS="europe"
  INPUT="$WORK/europe.rail.osm.pbf"
  STORE=backend/data/gtfs-store.bin
  HEAP=3g
elif [[ "${1:-}" == world ]]; then
  EXTRACTS="planet"
  INPUT="$WORK/planet.rail.osm.pbf"
  STORE=backend/data/gtfs-store.bin
  # Planetiler's heap for the planet's rail layer; its node map and features go to the work dir, memory-mapped
  HEAP=4g
else
  EXTRACTS=$(printf 'europe/%s ' $DEV_AREA)
  INPUT="$WORK/dev.rail.osm.pbf"
  STORE=backend/data/gtfs-dev-store.bin
  HEAP=2g
fi

# Downloads to a .part file first, so an interrupted download is never taken for a finished one
fetch() {
  [[ -f "$2" ]] && return
  echo "Downloading $1"
  curl -fL --retry 3 -o "$2.part" "$1"
  mv "$2.part" "$2"
}
[[ -f "$STORE" ]] || { echo "Missing $STORE: start the backend on this area's feeds once to build it" >&2; exit 1; }

hold_lock "$WORK/.lock"
fetch "https://github.com/onthegomap/planetiler/releases/download/v$PLANETILER_VERSION/planetiler.jar" "$JAR"
rails=()
for extract in $EXTRACTS; do
  name=$(basename "$extract")
  if [[ "$extract" == planet ]]; then
    fetch "https://planet.openstreetmap.org/pbf/planet-latest.osm.pbf" "$WORK/planet.osm.pbf"
  else
    fetch "https://download.geofabrik.de/$extract-latest.osm.pbf" "$WORK/$name.osm.pbf"
  fi
  scripts/rail-extract.sh "$WORK/$name.osm.pbf"
  rails+=("$WORK/$name.rail.osm.pbf")
done
# The tiles' bounds: the union of the extracts' header boxes. osmium merge writes no box, and Planetiler would then
# take the whole world, so MapLibre would ask for tiles far outside the data. Cut to Web Mercator's latitudes: the
# planet's box reaches ±90°, which MapLibre can't project, and it then draws no basemap at all (#104)
bounds=$(for rail in "${rails[@]}"; do osmium fileinfo -g header.boxes "$rail"; done | tr -d '()\r' | awk -F, '
  NR == 1 || $1 < w { w = $1 } NR == 1 || $2 < s { s = $2 } NR == 1 || $3 > e { e = $3 } NR == 1 || $4 > n { n = $4 }
  END { m = 85.0511; print w "," (s < -m ? -m : s) "," e "," (n > m ? m : n) }')
if (( ${#rails[@]} > 1 )); then
  # The copies it was merged from are kept next to it, as in scripts/rail-extract.sh. The word in front is there for the
  # option that marks the file as sorted: a file merged without it is written again, as the reader refuses it
  merged=$(echo sorted; for rail in "${rails[@]}"; do file_state "$rail"; done)
  if [[ ! -f "$INPUT" || "$(cat "$INPUT.from" 2> /dev/null)" != "$merged" ]]; then
    echo "Writing $INPUT"
    osmium merge "${rails[@]}" --output-header=sorting=Type_then_ID --overwrite --output-format=pbf \
      --output="$INPUT.$$.part" --no-progress
    mv "$INPUT.$$.part" "$INPUT"
    echo "$merged" > "$INPUT.from"
  fi
fi

[[ "${!#}" != extracts ]] || exit 0

jar=$(backend_jar)
java_tool "$jar" RailTilesBuild -Xmx3g "$(native_path "$STORE")" "$(native_path "$INPUT")" "$(native_path "$JAR")" \
  "$bounds" "$HEAP" "$OUT" backend/data/untimed-lines.json
echo "Rail tiles in $OUT: $(du -h "$OUT" | cut -f1)"
