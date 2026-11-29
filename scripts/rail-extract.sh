#!/usr/bin/env bash
# Writes the rail-only extract (#140) next to an OSM extract: <name>.osm.pbf -> <name>.rail.osm.pbf, the input of
# scripts/rail-tiles.sh and scripts/rail-tracks.sh, about 1 % of the full one. Rebuilt only when the source extract
# is newer. Needs osmium-tool (docs/decisions.md, #139).
# Usage: scripts/rail-extract.sh <work dir>/<name>.osm.pbf
set -euo pipefail
src=$1
out=${src%.osm.pbf}.rail.osm.pbf
[[ -f "$out" && ! "$src" -nt "$out" ]] && exit 0
echo "Writing $out"
# Every way with a railway tag, all its tags, and the nodes it references; osmium keeps the header (bounding box,
# osmosis_replication_*), which Planetiler reads for the bounds and copies into metadata.json. Both builds read
# nothing else: every rule in scripts/rail-tiles.yml and TrackNetworkExtract matches railway ways, so a rule on
# another key must widen this filter. The .part file keeps an interrupted run from passing for a finished one.
osmium tags-filter "$src" w/railway --overwrite --output-format=pbf --output="$out.part" --no-progress
mv "$out.part" "$out"
