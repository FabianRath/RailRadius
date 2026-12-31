#!/usr/bin/env bash
# Brings all map and name files up to date after a new store or a new OSM extract: the rail tiles with the lines without
# timetable (scripts/rail-tiles.sh), the track network (scripts/rail-tracks.sh) and the station names
# (scripts/station-names.sh). Each does only what its inputs ask for, so after a new store only the lines without
# timetable are built. After a new extract the track network and the names are built side by side and the tiles after
# them: all at once need more memory than 16 GB leave, and took 160 s instead of 60.
# With base, the base map's tiles (scripts/base-tiles.sh, #479) are built after them: the dev area's, or with world the
# whole world's, which takes a night. There is none of Europe alone.
# Usage: scripts/map-files.sh [europe|world] [base]
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib/backend-jar.sh
base=""
if [[ "${!#:-}" == base ]]; then
  base=1
  set -- "${@:1:$#-1}"
  [[ "${1:-}" != europe ]] || { echo "The base map has no europe: map-files.sh world base" >&2; exit 2; }
fi
# One lock for all it starts
hold_lock "$WORK/.lock"

# Before the others start, as all three read the extracts' copies and run the jar
# The base map's copy comes from the same read of the planet as the others
EXTRACT_BASE_MAP=$base scripts/rail-tiles.sh "$@" extracts
backend_jar > /dev/null

scripts/station-names.sh "$@" &
names=$!
failed=0
scripts/rail-tracks.sh "$@" || failed=1
wait "$names" || failed=1
scripts/rail-tiles.sh "$@" || failed=1
[[ -z "$base" ]] || scripts/base-tiles.sh "$@" || failed=1
exit "$failed"
