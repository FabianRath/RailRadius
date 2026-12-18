#!/usr/bin/env bash
# Checks scripts/rail-extract.sh (#140, #205, #247) on the fixture rail-extract.osm: the rail-only copy keeps railway
# ways with all their tags and the train routes with their members, and drops other ways, relations and nodes; the
# names copy keeps place and station nodes with their tags; both keep the header but for its generator. Needs
# osmium-tool.
# Usage: scripts/test/rail-extract-test.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
osmium cat scripts/test/rail-extract.osm --output="$dir/test.osm.pbf" --no-progress \
  --output-header=osmosis_replication_timestamp=2026-11-27T21:21:42Z \
  --output-header=osmosis_replication_sequence_number=4567 \
  --output-header=osmosis_replication_base_url=https://download.geofabrik.de/europe/test-updates
scripts/rail-extract.sh "$dir/test.osm.pbf"

fail() { echo "FAIL: $1" >&2; exit 1; }
header() { osmium fileinfo "$1" | sed -n '/^Header:/,/^\[/p' | grep -v generator=; }
opl() { osmium cat "$1" --output-format=opl --no-progress | tr -d '\r'; }
for copy in rail names; do
  [[ "$(header "$dir/test.osm.pbf")" == "$(header "$dir/test.$copy.osm.pbf")" ]] || fail "$copy: header changed"
done
header "$dir/test.rail.osm.pbf" | grep -q '(16,47,17,48)' || fail "bounding box lost"
[[ ! -e "$dir/test.rail-names.osm.pbf.part" ]] || fail "the shared pass's file was left behind"
rail='n1 v1 dV c0 t i0 u T x16.1 y47.1
n2 v1 dV c0 t i0 u T x16.2 y47.2
n3 v1 dV c0 t i0 u T x16.3 y47.3
n5 v1 dV c0 t i0 u T x16.5 y47.5
n6 v1 dV c0 t i0 u T x16.6 y47.6
n13 v1 dV c0 t i0 u Tpublic_transport=stop_position x16.15 y47.15
w10 v1 dV c0 t i0 u Trailway=rail,usage=main,gauge=1435 Nn1,n2,n3
w12 v1 dV c0 t i0 u Trailway=construction,construction=rail Nn5,n6
r20 v1 dV c0 t i0 u Ttype=route,route=train Mn13@stop,w10@'
actual=$(opl "$dir/test.rail.osm.pbf")
[[ "$actual" == "$rail" ]] || fail "rail-only copy differs:"$'\n'"$actual"
names='n7 v1 dV c0 t i0 u Trailway=station,name=Teststadt x16.7 y47.7
n8 v1 dV c0 t i0 u Tplace=town,name=Teststadt,name:en=Testtown,wikidata=Q123 x16.8 y47.8'
actual=$(opl "$dir/test.names.osm.pbf")
[[ "$actual" == "$names" ]] || fail "names copy differs:"$'\n'"$actual"

# Up to date: not written again
touch -d '2000-01-01' "$dir/test.osm.pbf"
[[ -z "$(scripts/rail-extract.sh "$dir/test.osm.pbf")" ]] || fail "rewritten although up to date"
# Only the names copy missing: only it is written, the rail-only copy stays as it is
rm "$dir/test.names.osm.pbf"
touch -d '2001-01-01' "$dir/test.rail.osm.pbf"
[[ "$(scripts/rail-extract.sh "$dir/test.osm.pbf")" == "Writing $dir/test.names.osm.pbf" ]] || fail "not only names"
[[ "$(opl "$dir/test.names.osm.pbf")" == "$names" ]] || fail "names copy differs when written alone"
[[ "$(date -r "$dir/test.rail.osm.pbf" +%Y)" == 2001 ]] || fail "rail-only copy rewritten"
# Rail filter changed: only the rail-only copy written again
echo w/railway > "$dir/test.rail.osm.pbf.filter"
[[ "$(scripts/rail-extract.sh "$dir/test.osm.pbf")" == "Writing $dir/test.rail.osm.pbf" ]] || fail "not only rail"
[[ "$(opl "$dir/test.rail.osm.pbf")" == "$rail" ]] || fail "rail-only copy differs after its filter changed"
# Source newer: both written again
touch "$dir/test.osm.pbf"
[[ "$(scripts/rail-extract.sh "$dir/test.osm.pbf")" == "Writing $dir/test.rail.osm.pbf and $dir/test.names.osm.pbf" ]] \
  || fail "not both rewritten after the source changed"
echo "rail-extract: OK"
