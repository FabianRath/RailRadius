#!/usr/bin/env bash
# Builds the rail-only basemap tiles (#93, #98) into backend/data/rail-tiles/, which the backend serves at /tiles/rail/.
# Downloads the Geofabrik extracts and the pinned Planetiler jar into the work dir when missing (default
# backend/data/osm-rail/, gitignored; RAIL_TILES_WORK moves it to a disk with room for Europe, e.g. E:/TMP/osm-rail: on
# Windows with its drive letter, as Java reads /f/TMP as C:\f\TMP).
# Planetiler reads one OSM file per run: the dev area is one run per country, joined by rail-tiles-merge.mjs; europe
# is one run on the Europe extract. Each run reads the extract's rail-only copy (#141, scripts/rail-extract.sh), which
# gives the same tiles as the full one in a fraction of the time. Needs Java 21+, Node and osmium-tool.
# Usage: scripts/rail-tiles.sh [europe]
set -euo pipefail
cd "$(dirname "$0")/.."
PLANETILER_VERSION=0.10.2
WORK=${RAIL_TILES_WORK:-backend/data/osm-rail}
OUT=backend/data/rail-tiles
JAR="$WORK/planetiler-$PLANETILER_VERSION.jar"
if [[ "${1:-}" == europe ]]; then
  EXTRACTS="europe"
  # Europe's rail-only extract peaked at 3.2 GB of heap; the node map (~1 GB) goes to the tmpdir, memory-mapped
  HEAP=6g
else
  EXTRACTS="europe/austria europe/hungary europe/slovakia"
  HEAP=2g
fi

# Downloads to a .part file first, so an interrupted download is never taken for a finished one
fetch() {
  [[ -f "$2" ]] && return
  echo "Downloading $1"
  curl -fL --retry 3 -o "$2.part" "$1"
  mv "$2.part" "$2"
}

mkdir -p "$WORK"
fetch "https://github.com/onthegomap/planetiler/releases/download/v$PLANETILER_VERSION/planetiler.jar" "$JAR"
# The dev area's parts are kept in $PARTS/<name>/ (on OUT's drive, so the merge reads them without a copy) with a key
# of every input Planetiler's output depends on in $PARTS/<name>.key: a rerun reuses each part whose key still matches
# and only merges (#138). The key is written after Planetiler finished, so a part left half-written by an interrupted
# run is never reused. Europe's single part is moved into place instead, as copying its 88k files would cost more
# than rebuilding it.
PARTS=$OUT-parts
keep=$(( $(wc -w <<< "$EXTRACTS") > 1 ))
parts=()
keys=""
inputs="\"planetiler-$PLANETILER_VERSION.jar\", \"rail-tiles.yml\""
for extract in $EXTRACTS; do
  name=$(basename "$extract")
  fetch "https://download.geofabrik.de/$extract-latest.osm.pbf" "$WORK/$name.osm.pbf"
  scripts/rail-extract.sh "$WORK/$name.osm.pbf"
  part="$PARTS/$name"
  # Planetiler takes the output as a URI, and would read a drive letter as its scheme
  uri="$part"
  [[ "$part" == ?:* ]] && uri="file:///$part"
  args=(generate-custom --schema=scripts/rail-tiles.yml --osm_path="$WORK/$name.rail.osm.pbf"
    --output="$uri?format=files" --tile_compression=none --tmpdir="$WORK/tmp" --storage=mmap)
  key="planetiler $PLANETILER_VERSION ${args[*]}
$(sha256sum "$WORK/$name.rail.osm.pbf" scripts/rail-tiles.yml | cut -d' ' -f1)"
  parts+=("$part")
  keys+="$key"$'\n'
  inputs+=", \"$name.rail.osm.pbf\""
  if (( keep )) && [[ -d "$part" && "$(cat "$part.key" 2>/dev/null)" == "$key" ]]; then
    echo "Reusing $part: its inputs are unchanged"
    continue
  fi
  rm -rf "$part.key" "$part"
  mkdir -p "$PARTS"
  # No --force, so Planetiler's own check stops the run when the disk is too small
  java -Xmx$HEAP -jar "$JAR" "${args[@]}"
  if (( keep )); then echo "$key" > "$part.key"; fi
done
# Built next to the served folder and swapped in at the end, so the backend never serves half a tileset
rm -rf "$OUT.new"
if (( ${#parts[@]} == 1 )); then
  mv "${parts[0]}" "$OUT.new"
  rmdir "$PARTS" 2>/dev/null || true
else
  node scripts/rail-tiles-merge.mjs "$OUT.new" "${parts[@]}"
fi
# Inside the folder, so it moves with the tiles it describes (#156); the hash is of every run's key
cat > "$OUT.new/build.json" <<EOF
{
  "builtAt" : "$(date -u +%Y-%m-%dT%H:%M:%SZ)",
  "sourceHash" : "$(printf '%s' "$keys" | sha256sum | cut -d' ' -f1)",
  "inputs" : [ $inputs ]
}
EOF
rm -rf "$OUT" "$WORK/tmp"
mv "$OUT.new" "$OUT"
# No size (du): on Windows the first stat of each freshly written file waits, ~5 min over Europe's 88k tiles (#166)
echo "Rail tiles in $OUT: $(find "$OUT" -name '*.pbf' | wc -l) tiles"
