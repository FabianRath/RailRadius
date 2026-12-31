#!/usr/bin/env bash
# Writes small copies next to an OSM extract <name>.osm.pbf, each rebuilt only when it was not made from the extract
# as it is now. Needs Java 25 and Maven.
# - <name>.rail.osm.pbf (#140), the input of scripts/rail-tiles.sh and scripts/rail-tracks.sh, about 1 % of the
#   extract: every way with a railway tag, all its tags, and the nodes it references; and the train routes
#   (route=train relations) with their members, for the lines without timetable (#247, UntimedLinesExtract). The
#   builds read nothing else: every rule in scripts/rail-tiles.yml and TrackNetworkExtract matches railway ways, so a
#   rule on another key must widen this filter.
# - <name>.names.osm.pbf (#205), the input of scripts/station-names.sh: the place nodes (city, town, village) and the
#   station and halt nodes, with all their tags. Only nodes: places and stations mapped as areas are rare, and
#   reading an area's position would need its nodes too.
# - <name>.base.osm.pbf (#479), only with EXTRACT_BASE_MAP set: the input of scripts/base-tiles.sh. Water, waterways,
#   the coast, glaciers, borders down to the states' and the disputed ones, and the places. A country or state brings
#   its own ways and nodes but not the relations it has as members. The planet's is about 12 GB and takes 3.5 GB of
#   heap, so only who builds the base map asks for it; then all copies come from one read.
# The copies hold what "osmium tags-filter" would write, but OsmExtractFilter reads the extract once for both, where
# osmium reads it four times for the relations alone (#416): reading is the slow part (the planet: 96 GB from a hard
# disk). The extract must be sorted (nodes, ways, relations, each by ID) and say so in its header, as Geofabrik's and
# the planet do; any other is refused ("osmium sort" makes it one). The copies keep the header (bounding box,
# osmosis_replication_*), which Planetiler reads for the bounds and copies into metadata.json. The .part files keep an
# interrupted run from passing for a finished one; each run has its own, as the Java of a killed one may still write.
# Next to each copy its record (<copy>.filter) holds its filter, the filter program's version, the extract's size and
# time from before the read and the copy's own: a changed filter or version writes it again, and so does a copy that was
# replaced, another extract, also one with an older time (a download can keep the server's), or one put in place while
# the old one was read, which is an error besides.
# Usage: scripts/rail-extract.sh <work dir>/<name>.osm.pbf
set -euo pipefail
# From where the caller stands, as this script goes to the repo root
[[ "$1" == /* || "$1" == ?:* ]] && src=$1 || src=$PWD/$1
cd "$(dirname "$0")/.."
source scripts/lib/backend-jar.sh
base=${src%.osm.pbf}
rail=$base.rail.osm.pbf
names=$base.names.osm.pbf
map=$base.base.osm.pbf
RAIL_FILTER=(w/railway r/route=train)
NAMES_FILTER=(n/place=city,town,village n/railway=station,halt)
# Smaller waters that are filed under water=, as OpenMapTiles reads them
WATERS=water=river,stream,canal,ditch,drain,pond,basin,wastewater
BASE_FILTER=(--own-members-only
  w/waterway=river,stream,canal,drain,ditch,dock,riverbank w/natural=water,glacier,coastline,spring
  w/landuse=reservoir,basin,salt_pond w/leisure=swimming_pool w/$WATERS
  r/waterway=river,stream,canal,dock,riverbank r/natural=water,glacier,spring r/landuse=reservoir,basin,salt_pond
  r/leisure=swimming_pool r/$WATERS
  r/admin_level=2,3,4 r/claimed_by,disputed_by,disputed,dispute
  n/place=country,state,province,continent,city,town,village)
# Raised by hand when a change to OsmExtractFilter changes what the copies hold: the existing ones are written again
FILTER_VERSION=1

# Two scripts of one run may ask for the same copies at the same time
hold_lock "$base.lock"
state=$(file_state "$src")
# Left by killed runs; one that is still written to may not go
rm -f "$base".*.osm.pbf.*.part 2> /dev/null || true

# origin <copy> <filter>...: what the copy's .filter file says when it is up to date
origin() { printf '%s\n' "${*:2}" "version $FILTER_VERSION" "$state" "$(file_state "$1")"; }
# stale <copy> <filter>...
stale() { [[ ! -f "$1" || "$(cat "$1.filter" 2> /dev/null)" != "$(origin "$@")" ]]; }
# finish <copy> <filter>...: moves the copy in place, then records what it was made of. Before that the old record goes,
# so a run that is killed in between leaves a copy without one
finish() {
  [[ "$(file_state "$src")" == "$state" ]] || { echo "$src was replaced while it was read: run again" >&2; exit 1; }
  rm -f "$1.filter"
  mv "$1.$$.part" "$1"
  origin "$@" > "$1.filter"
}
due=()
options=()
# want <copy> <filter>...: the copy is written by this run, into <copy>.<process>.part
want() {
  stale "$@" || return 0
  due+=("$1")
  options+=("--output=$(native_path "$1.$$.part")" "${@:2}")
}

want "$rail" "${RAIL_FILTER[@]}"
want "$names" "${NAMES_FILTER[@]}"
# The IDs of the planet's rail nodes alone can take 1.7 GB as bits (IdSet)
heap=4g
if [[ -n "${EXTRACT_BASE_MAP:-}" ]] && stale "$map" "${BASE_FILTER[@]}"; then
  want "$map" "${BASE_FILTER[@]}"
  heap=6g
fi
(( ${#due[@]} )) || exit 0
list=${due[*]}
echo "Writing ${list// / and }"
jar=$(backend_jar)
# Its log to stderr, so that stdout says only what is written
java_tool "$jar" OsmExtractFilter "-Xmx$heap" "$(native_path "$src")" "${options[@]}" >&2
for copy in "${due[@]}"; do
  case "$copy" in
    "$rail") finish "$rail" "${RAIL_FILTER[@]}" ;;
    "$names") finish "$names" "${NAMES_FILTER[@]}" ;;
    *) finish "$map" "${BASE_FILTER[@]}" ;;
  esac
done
