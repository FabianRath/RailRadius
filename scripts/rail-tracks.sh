#!/usr/bin/env bash
# Builds the track network (#110) into backend/data/rail-tracks.bin, which the backend routes journeys on so their
# lines follow the tracks. Reads the OSM extracts that scripts/rail-tiles.sh downloads (run that first), from the
# same work dir (RAIL_TILES_WORK), so the lines follow the tracks the rail tiles draw; like it, their rail-only copies
# (#142, scripts/rail-extract.sh). Needs Java 25, Maven and osmium-tool.
# A running backend reads the file at its next start.
# world: Europe and the regions beyond it that have feeds (#202), cut from the planet's rail-only copy that
# scripts/rail-tiles.sh world writes; not the whole planet, whose network would take ~3x Europe's heap on the server.
# Usage: scripts/rail-tracks.sh [europe|world]
set -euo pipefail
cd "$(dirname "$0")/.."
WORK=${RAIL_TILES_WORK:-backend/data/osm-rail}
OUT=backend/data/rail-tracks.bin
if [[ "${1:-}" == europe ]]; then
  NAMES="europe"
  HEAP=12g
elif [[ "${1:-}" == world ]]; then
  NAMES="europe china japan southeast-asia north-america oceania caucasus israel morocco costa-rica sao-paulo jakarta"
  HEAP=12g
else
  NAMES="austria hungary slovakia"
  HEAP=3g
fi
native_path() { cygpath -m "$1" 2> /dev/null || echo "$1"; }
# A region's rail-only copy cut from the planet's by its box (west,south,east,north), unless it is newer already
cut_from_planet() {
  local planet="$WORK/planet.rail.osm.pbf" out="$WORK/$1.rail.osm.pbf"
  [[ -f "$planet" ]] || { echo "Missing $planet: run scripts/rail-tiles.sh world first" >&2; exit 1; }
  [[ -f "$out" && ! "$planet" -nt "$out" ]] && return
  echo "Writing $out"
  osmium extract --bbox "$2" "$planet" --overwrite --output-format=pbf --output="$out.part" --no-progress
  mv "$out.part" "$out"
}
if [[ "${1:-}" == world ]]; then
  # China with Hong Kong, Macau and the Laos line to Vientiane, as far as the China feed goes; Korea and Taiwan too
  cut_from_planet china 73,17.5,135,54
  # Japan from Okinawa to Hokkaido; the overlap with China's box is merged, as nodes and edges are deduplicated
  cut_from_planet japan 122.9,24,146,46
  # Thailand, Peninsular Malaysia and Singapore
  cut_from_planet southeast-asia 97,1,106,21
  # The United States and Canada, from Prince Rupert and Churchill to Halifax and Miami
  cut_from_planet north-america -131,24,-59,59.5
  # South-east Australia from Adelaide to Brisbane, and New Zealand's North Island lines
  cut_from_planet oceania 136,-47.5,179,-24
  # Georgia, Armenia and the line to Baku, east of the Europe extract
  cut_from_planet caucasus 39.5,38.8,50.5,43.6
  cut_from_planet israel 34.2,29.4,35.8,33.4
  # Morocco from Tangier and Oujda to Marrakech
  cut_from_planet morocco -9.9,30.2,-1.6,35.9
  # The San José commuter lines
  cut_from_planet costa-rica -84.5,9.7,-83.7,10.15
  # São Paulo's CPTM lines
  cut_from_planet sao-paulo -47.2,-24,-46.1,-23
  # Jakarta's KRL Commuter Line to Bogor, Cikarang, Rangkasbitung and Merak
  cut_from_planet jakarta 105.8,-6.95,107.3,-5.95
fi

extracts=()
for name in $NAMES; do
  extract="$WORK/$name.osm.pbf"
  rail="$WORK/$name.rail.osm.pbf"
  if [[ -f "$extract" ]]; then
    scripts/rail-extract.sh "$extract"
  elif [[ ! -f "$rail" ]]; then
    echo "Missing $extract: run scripts/rail-tiles.sh ${1:-} first" >&2
    exit 1
  fi
  extracts+=("$(native_path "$rail")")
done
mvn -q -f backend/pom.xml package -DskipTests
jar=$(ls backend/target/railradius-backend-*.jar)
# Writes the network next to the file and swaps it in, then its build info (#156)
java -Xmx$HEAP -cp "$(native_path "$jar")" -Dloader.main=com.railradius.service.TrackNetworkExtract \
  org.springframework.boot.loader.launch.PropertiesLauncher "$(native_path "$OUT")" "${extracts[@]}"
echo "Track network in $OUT: $(du -sh "$OUT" | cut -f1)"
