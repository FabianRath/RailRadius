#!/usr/bin/env bash
# Brings all map and name files up to date after a new store or a new OSM extract: the rail tiles with the lines without
# timetable (scripts/rail-tiles.sh), the track network (scripts/rail-tracks.sh) and the station names
# (scripts/station-names.sh). Each does only what its inputs ask for, so after a new store only the lines without
# timetable are built. After a new extract the track network and the names are built side by side and the tiles after
# them: all at once need more memory than 16 GB leave, and took 160 s instead of 60.
# Usage: scripts/map-files.sh [europe|world]
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib/backend-jar.sh
source scripts/lib/work-lock.sh
area=("$@")
# One lock for all it starts
hold_lock "${RAIL_TILES_WORK:-backend/data/osm-rail}/.lock"

# Before the others start, as all three read the extracts' copies and run the jar
scripts/rail-tiles.sh "${area[@]}" extracts
backend_jar > /dev/null

scripts/station-names.sh "${area[@]}" &
names=$!
failed=0
scripts/rail-tracks.sh "${area[@]}" || failed=1
wait "$names" || failed=1
scripts/rail-tiles.sh "${area[@]}" || failed=1
exit "$failed"
