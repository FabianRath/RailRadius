#!/usr/bin/env bash
# Checks scripts/rail-extract.sh (#140) on the fixture rail-extract.osm: railway ways kept with all their tags, other
# ways, relations and nodes on no railway way dropped, the header kept but for its generator. Needs osmium-tool.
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
[[ "$(header "$dir/test.osm.pbf")" == "$(header "$dir/test.rail.osm.pbf")" ]] || fail "header changed"
header "$dir/test.rail.osm.pbf" | grep -q '(16,47,17,48)' || fail "bounding box lost"
expected='n1 v1 dV c0 t i0 u T x16.1 y47.1
n2 v1 dV c0 t i0 u T x16.2 y47.2
n3 v1 dV c0 t i0 u T x16.3 y47.3
n5 v1 dV c0 t i0 u T x16.5 y47.5
n6 v1 dV c0 t i0 u T x16.6 y47.6
w10 v1 dV c0 t i0 u Trailway=rail,usage=main,gauge=1435 Nn1,n2,n3
w12 v1 dV c0 t i0 u Trailway=construction,construction=rail Nn5,n6'
actual=$(osmium cat "$dir/test.rail.osm.pbf" --output-format=opl --no-progress | tr -d '\r')
[[ "$actual" == "$expected" ]] || fail "content differs:"$'\n'"$actual"

# Up to date: not written again
touch -d '2000-01-01' "$dir/test.osm.pbf"
[[ -z "$(scripts/rail-extract.sh "$dir/test.osm.pbf")" ]] || fail "rewritten although up to date"
# Source newer: written again
touch "$dir/test.osm.pbf"
[[ -n "$(scripts/rail-extract.sh "$dir/test.osm.pbf")" ]] || fail "not rewritten after the source changed"
echo "rail-extract: OK"
