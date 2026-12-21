#!/usr/bin/env bash
# Builds the rail-only basemap tiles (#93, #98) into backend/data/rail-tiles.pmtiles (#173), which the backend serves at
# /tiles/rail/. Downloads the Geofabrik extracts and the pinned Planetiler jar into the work dir when missing (default
# backend/data/osm-rail/, gitignored; RAIL_TILES_WORK moves it to a disk with room for Europe, e.g. E:/TMP/osm-rail: on
# Windows with its drive letter, as Java reads /f/TMP as C:\f\TMP).
# Planetiler reads each extract's rail-only copy (#141, scripts/rail-extract.sh), which gives the same tiles as the
# full one in a fraction of the time. It takes one OSM file per run, so the dev area's three rail-only copies are
# first merged into one with osmium; europe is the one Europe extract, world the planet (#104, #202).
# The tiles' untimed layer holds the rail lines without timetable (#247): UntimedLinesExtract writes the track of the
# OSM train routes that no station of the store covers as GeoJSON into the work dir, which Planetiler reads as a
# second source, and their stops into backend/data/untimed-lines.json, which the network reach rides (#297). The dev
# area is checked against the dev store, Europe and the world against the full one, so build
# that store first. Needs Java 25, Maven and osmium-tool.
# Usage: scripts/rail-tiles.sh [europe|world]
set -euo pipefail
cd "$(dirname "$0")/.."
PLANETILER_VERSION=0.10.2
WORK=${RAIL_TILES_WORK:-backend/data/osm-rail}
OUT=backend/data/rail-tiles.pmtiles
JAR="$WORK/planetiler-$PLANETILER_VERSION.jar"
if [[ "${1:-}" == europe ]]; then
  EXTRACTS="europe"
  INPUT="$WORK/europe.rail.osm.pbf"
  STORE=backend/data/gtfs-store.bin
  # Europe's rail-only extract peaked at 3.2 GB of heap; the node map (~1 GB) goes to the tmpdir, memory-mapped
  HEAP=6g
elif [[ "${1:-}" == world ]]; then
  EXTRACTS="planet"
  INPUT="$WORK/planet.rail.osm.pbf"
  STORE=backend/data/gtfs-store.bin
  # About three times Europe's rail (#104)
  HEAP=10g
else
  EXTRACTS="europe/austria europe/hungary europe/slovakia"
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
native_path() { cygpath -m "$1" 2> /dev/null || echo "$1"; }
[[ -f "$STORE" ]] || { echo "Missing $STORE: start the backend on this area's feeds once to build it" >&2; exit 1; }

mkdir -p "$WORK"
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
  newer=0
  for rail in "${rails[@]}"; do [[ "$rail" -nt "$INPUT" ]] && newer=1; done
  if [[ ! -f "$INPUT" ]] || (( newer )); then
    echo "Writing $INPUT"
    osmium merge "${rails[@]}" --overwrite --output-format=pbf --output="$INPUT.part" --no-progress
    mv "$INPUT.part" "$INPUT"
  fi
fi

untimed="$WORK/untimed-lines.geojson"
lines=backend/data/untimed-lines.json
mvn -q -f backend/pom.xml package -DskipTests
jar=$(ls backend/target/railradius-backend-*.jar)
java -Xmx$HEAP -cp "$(native_path "$jar")" -Dloader.main=com.railradius.service.UntimedLinesExtract \
  org.springframework.boot.loader.launch.PropertiesLauncher "$(native_path "$STORE")" "$(native_path "$untimed")" \
  "$(native_path "$lines")" "$(native_path "$INPUT")"

# Built next to the served file and moved over it at the end, so the backend never serves half a tileset. Planetiler
# takes the output as a URI, and would read a drive letter as its scheme; the format is named as .part is no extension
# it knows
uri="$OUT.part"
[[ "$uri" == ?:* ]] && uri="file:///$uri"
rm -f "$OUT.part"
# No --force, so Planetiler's own check stops the run when the disk is too small. The tiles are stored gzipped, as
# the backend sends them (Content-Encoding: gzip)
args=(generate-custom --schema=scripts/rail-tiles.yml --osm_path="$INPUT" --untimed_path="$untimed" --bounds="$bounds"
  --output="$uri?format=pmtiles" --tile_compression=gzip --tmpdir="$WORK/tmp" --storage=mmap)
java -Xmx$HEAP -jar "$JAR" "${args[@]}"
rm -rf "$WORK/tmp"
key="planetiler $PLANETILER_VERSION ${args[*]}
$(sha256sum "${rails[@]}" "$untimed" scripts/rail-tiles.yml | cut -d' ' -f1)"
inputs="\"planetiler-$PLANETILER_VERSION.jar\", \"rail-tiles.yml\", \"$(basename "$STORE")\", \"untimed-lines.geojson\""
for rail in "${rails[@]}"; do inputs+=", \"$(basename "$rail")\""; done
mv "$OUT.part" "$OUT"
# After the move, so build info never describes a file that is not in place (#156)
cat > "$OUT.build.json" <<EOF
{
  "builtAt" : "$(date -u +%Y-%m-%dT%H:%M:%SZ)",
  "sourceHash" : "$(printf '%s' "$key" | sha256sum | cut -d' ' -f1)",
  "inputs" : [ $inputs ]
}
EOF
echo "Rail tiles in $OUT: $(du -h "$OUT" | cut -f1)"
