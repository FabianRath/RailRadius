#!/usr/bin/env bash
# Writes two small copies next to an OSM extract <name>.osm.pbf, each rebuilt only when it was not made from the extract
# as it is now. Needs osmium-tool (docs/decisions.md, #139).
# - <name>.rail.osm.pbf (#140), the input of scripts/rail-tiles.sh and scripts/rail-tracks.sh, about 1 % of the
#   extract: every way with a railway tag, all its tags, and the nodes it references; and the train routes
#   (route=train relations) with their members, for the lines without timetable (#247, UntimedLinesExtract). The
#   builds read nothing else: every rule in scripts/rail-tiles.yml and TrackNetworkExtract matches railway ways, so a
#   rule on another key must widen this filter.
# - <name>.names.osm.pbf (#205), the input of scripts/station-names.sh: the place nodes (city, town, village) and the
#   station and halt nodes, with all their tags. Only nodes: places and stations mapped as areas are rare, and
#   reading an area's position would need its nodes too.
# osmium keeps the header (bounding box, osmosis_replication_*), which Planetiler reads for the bounds and copies into
# metadata.json. When both copies are due, one pass over the extract writes what both need and each is cut from that:
# reading the extract is the slow part (the planet: 20 min). The .part files keep an interrupted run from passing for
# a finished one; each run has its own, as the osmium of a killed one may still write. Next to each copy its record
# (<copy>.filter) holds its filter, the extract's size and time from before the pass and the copy's own: a changed
# filter writes it again, and so does a copy that was replaced, another extract, also one with an older time (a download
# can keep the server's), or one put in place while the old one was read, which is an error besides.
# Usage: scripts/rail-extract.sh <work dir>/<name>.osm.pbf
set -euo pipefail
# From where the caller stands, as this script goes to the repo root
[[ "$1" == /* || "$1" == ?:* ]] && src=$1 || src=$PWD/$1
cd "$(dirname "$0")/.."
source scripts/lib/backend-jar.sh
source scripts/lib/work-lock.sh
base=${src%.osm.pbf}
rail=$base.rail.osm.pbf
names=$base.names.osm.pbf
RAIL_FILTER=(w/railway r/route=train)
NAMES_FILTER=(n/place=city,town,village n/railway=station,halt)

# Two scripts of one run may ask for the same copies at the same time
hold_lock "$base.lock"
state=$(file_state "$src")
# Left by killed runs; one that is still written to may not go
rm -f "$base".*.osm.pbf.*.part 2> /dev/null || true

# origin <copy> <filter>...: what the copy's .filter file says when it is up to date
origin() { printf '%s\n' "${*:2}" "$state" "$(file_state "$1")"; }
# stale <copy> <filter>...
stale() { [[ ! -f "$1" || "$(cat "$1.filter" 2> /dev/null)" != "$(origin "$@")" ]]; }
# finish <copy> <filter>...: moves the copy in place, then records what it was made of. Before that the old record goes,
# so a run that is killed in between leaves a copy without one
finish() {
  [[ "$(file_state "$src")" == "$state" ]] || { echo "$src was replaced while it was read: run this again" >&2; exit 1; }
  rm -f "$1.filter"
  mv "$1.$$.part" "$1"
  origin "$@" > "$1.filter"
}
# filter <input> <output> <expression>...; writes <output>.<process>.part
filter() {
  osmium tags-filter "$1" "${@:3}" --input-format=pbf --overwrite --output-format=pbf --output="$2.$$.part" \
    --no-progress
}

if stale "$rail" "${RAIL_FILTER[@]}" && stale "$names" "${NAMES_FILTER[@]}"; then
  echo "Writing $rail and $names"
  both=$base.rail-names.osm.pbf
  filter "$src" "$both" "${RAIL_FILTER[@]}" "${NAMES_FILTER[@]}"
  filter "$both.$$.part" "$rail" "${RAIL_FILTER[@]}"
  filter "$both.$$.part" "$names" "${NAMES_FILTER[@]}"
  rm "$both.$$.part"
  finish "$rail" "${RAIL_FILTER[@]}"
  finish "$names" "${NAMES_FILTER[@]}"
elif stale "$rail" "${RAIL_FILTER[@]}"; then
  echo "Writing $rail"
  filter "$src" "$rail" "${RAIL_FILTER[@]}"
  finish "$rail" "${RAIL_FILTER[@]}"
elif stale "$names" "${NAMES_FILTER[@]}"; then
  echo "Writing $names"
  filter "$src" "$names" "${NAMES_FILTER[@]}"
  finish "$names" "${NAMES_FILTER[@]}"
fi
