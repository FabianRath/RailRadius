#!/usr/bin/env bash
# Builds the track network (#110) into backend/data/rail-tracks.bin, which the backend routes journeys on so their
# lines follow the tracks. Reads the OSM extracts that scripts/rail-tiles.sh downloads (run that first), from the
# same work dir (RAIL_TILES_WORK), so the lines follow the tracks the rail tiles draw; like it, their rail-only copies
# (#142, scripts/rail-extract.sh). Needs Java 25 and Maven.
# A running backend reads the file at its next start.
# world: Europe and the regions beyond it that have feeds (#202, scripts/track-regions.txt), taken from the planet's
# rail-only copy that scripts/rail-tiles.sh world writes; not the whole planet, whose network would take ~3x Europe's
# heap on the server.
# Usage: scripts/rail-tracks.sh [europe|world]
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib/backend-jar.sh
WORK=${RAIL_TILES_WORK:-backend/data/osm-rail}
OUT=backend/data/rail-tracks.bin
if [[ "${1:-}" == europe ]]; then
  NAMES="europe"
elif [[ "${1:-}" == world ]]; then
  NAMES="europe planet"
else
  NAMES="austria hungary slovakia"
fi
hold_lock "$WORK/.lock"
extracts=()
for name in $NAMES; do
  current_copy "$name" rail "${1:-}"
  # Of the planet only the regions beyond Europe
  [[ "$name" != planet ]] || copy+=@scripts/track-regions.txt
  extracts+=("$(native_path "$copy")")
done
jar=$(backend_jar)
# Writes the network next to the file and swaps it in, then its build info (#156). 2.2 GB are live at the world's peak
java -Xmx3g -cp "$(native_path "$jar")" -Dloader.main=com.railradius.service.TrackNetworkExtract \
  org.springframework.boot.loader.launch.PropertiesLauncher "$(native_path "$OUT")" "${extracts[@]}"
echo "Track network in $OUT: $(du -sh "$OUT" | cut -f1)"
