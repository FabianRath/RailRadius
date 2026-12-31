#!/usr/bin/env bash
# Checks scripts/rail-extract.sh (#140, #205, #247) on the fixture rail-extract.osm: the rail-only copy keeps railway
# ways with all their tags and the train routes with their members, and drops other ways, relations and nodes; the
# names copy keeps place and station nodes with their tags; both keep the header but for its generator. The base map's
# copy (#479) is written only when asked for, and takes no member relations. Then when the copies are written again, and what is refused. Needs Java 25, Maven and, to make and read the files, osmium-tool.
# Usage: scripts/test/rail-extract-test.sh
source "$(dirname "$0")/lib.sh"
# "sort" marks the file as sorted, which the script asks for
osmium sort scripts/test/rail-extract.osm --output="$dir/test.osm.pbf" --no-progress \
  --output-header=osmosis_replication_timestamp=2026-11-27T21:21:42Z \
  --output-header=osmosis_replication_sequence_number=4567 \
  --output-header=osmosis_replication_base_url=https://download.geofabrik.de/europe/test-updates
scripts/rail-extract.sh "$dir/test.osm.pbf"
[[ ! -e "$dir/test.base.osm.pbf" ]] || fail "wrote the base map's copy unasked"

header() { osmium fileinfo "$1" | sed -n '/^Header:/,/^\[/p' | grep -v generator=; }
opl() { osmium cat "$1" --output-format=opl --no-progress | tr -d '\r'; }
for copy in rail names; do
  [[ "$(header "$dir/test.osm.pbf")" == "$(header "$dir/test.$copy.osm.pbf")" ]] || fail "$copy: header changed"
done
header "$dir/test.rail.osm.pbf" | grep -q '(16,47,17,48)' || fail "bounding box lost"
[[ -z "$(ls "$dir"/*.part 2> /dev/null)" ]] || fail "a .part file was left behind"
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

[[ "$(EXTRACT_BASE_MAP=1 scripts/rail-extract.sh "$dir/test.osm.pbf")" == "Writing $dir/test.base.osm.pbf" ]] \
  || fail "not only the base map's copy written"
base=$(opl "$dir/test.base.osm.pbf" | cut -d ' ' -f 1 | tr '\n' ' ')
[[ "$base" == "n8 n30 n31 n32 n33 n34 w30 w31 r22 " ]] || fail "base map's copy differs: $base"
[[ -z "$(EXTRACT_BASE_MAP=1 scripts/rail-extract.sh "$dir/test.osm.pbf")" ]] || fail "base map's copy written again"

# Up to date: not written again
[[ -z "$(scripts/rail-extract.sh "$dir/test.osm.pbf")" ]] || fail "rewritten although up to date"
# Only the names copy missing: only it is written, the rail-only copy stays as it is
rm "$dir/test.names.osm.pbf"
written=$(stat -c %.9Y "$dir/test.rail.osm.pbf")
[[ "$(scripts/rail-extract.sh "$dir/test.osm.pbf")" == "Writing $dir/test.names.osm.pbf" ]] || fail "not only names"
[[ "$(opl "$dir/test.names.osm.pbf")" == "$names" ]] || fail "names copy differs when written alone"
[[ "$(stat -c %.9Y "$dir/test.rail.osm.pbf")" == "$written" ]] || fail "rail-only copy rewritten"
# A changed filter, and a record of an older version of the filter program: written again
sed -i '1s/.*/w\/railway/' "$dir/test.rail.osm.pbf.filter"
sed -i 's/^version .*/version 0/' "$dir/test.names.osm.pbf.filter"
[[ "$(scripts/rail-extract.sh "$dir/test.osm.pbf")" == "Writing $dir/test.rail.osm.pbf and $dir/test.names.osm.pbf" ]] \
  || fail "a changed filter or an old filter version kept"
[[ "$(opl "$dir/test.rail.osm.pbf")" == "$rail" ]] || fail "rail-only copy differs after its filter changed"
# A copy replaced by something else while its record stays: written again
cp "$dir/test.names.osm.pbf" "$dir/test.rail.osm.pbf"
[[ "$(scripts/rail-extract.sh "$dir/test.osm.pbf")" == "Writing $dir/test.rail.osm.pbf" ]] || fail "replaced copy kept"
[[ "$(opl "$dir/test.rail.osm.pbf")" == "$rail" ]] || fail "rail-only copy differs after it was replaced"
# Another source, though its time is older than the copies': both written again
touch -d '2000-01-01' "$dir/test.osm.pbf"
[[ "$(scripts/rail-extract.sh "$dir/test.osm.pbf")" == "Writing $dir/test.rail.osm.pbf and $dir/test.names.osm.pbf" ]] \
  || fail "not both rewritten after the source changed"
# A source put in place while the old one is read: an error, and the next run takes the new one
mkdir "$dir/bin"
cat > "$dir/bin/java" <<EOF
#!/bin/bash
"$(command -v java)" "\$@" || exit
[[ "\$*" != *OsmExtractFilter* || ! -f "$dir/next.osm.pbf" ]] || mv "$dir/next.osm.pbf" "$dir/test.osm.pbf"
EOF
chmod +x "$dir/bin/java"
osmium tags-filter "$dir/test.osm.pbf" w/railway n/place=town -o "$dir/next.osm.pbf" --no-progress
touch -d '2001-01-01' "$dir/next.osm.pbf"
rm "$dir/test.names.osm.pbf"
if PATH="$dir/bin:$PATH" scripts/rail-extract.sh "$dir/test.osm.pbf" > /dev/null 2>&1; then
  fail "a source replaced during the pass was not noticed"
fi
scripts/rail-extract.sh "$dir/test.osm.pbf" > /dev/null
[[ "$(opl "$dir/test.names.osm.pbf")" == "${names#*$'\n'}" ]] || fail "names copy is not of the new source"
[[ -z "$(opl "$dir/test.rail.osm.pbf" | grep route=train)" ]] || fail "rail-only copy is not of the new source"
[[ -z "$(scripts/rail-extract.sh "$dir/test.osm.pbf")" ]] || fail "rewritten although up to date"
# Two runs for the same copies at once
rm "$dir/test.rail.osm.pbf" "$dir/test.names.osm.pbf"
scripts/rail-extract.sh "$dir/test.osm.pbf" > "$dir/one.log" 2>&1 & one=$!
scripts/rail-extract.sh "$dir/test.osm.pbf" > "$dir/two.log" 2>&1 || fail "second run: $(cat "$dir/two.log")"
wait "$one" || fail "first run: $(cat "$dir/one.log")"
[[ "$(cat "$dir/one.log" "$dir/two.log" | grep -c '^Writing')" == 1 ]] || fail "both runs wrote the copies"

# A linked extract, such as planet.osm.pbf for a dated download: the copies stand next to the link, under its name
mkdir "$dir/linked"
if MSYS=winsymlinks:nativestrict ln -s "$dir/test.osm.pbf" "$dir/linked/link.osm.pbf" 2> /dev/null; then
  scripts/rail-extract.sh "$dir/linked/link.osm.pbf" > /dev/null
  [[ "$(opl "$dir/linked/link.names.osm.pbf")" == "${names#*$'\n'}" ]] || fail "copies of a link are not next to it"
else
  echo "rail-extract: the link check is skipped (ln -s makes no links here)"
fi

# Two extracts joined, so nodes after ways, and only the names copy due, which needs only the nodes: refused too
osmium cat "$dir/test.osm.pbf" "$dir/test.osm.pbf" --output="$dir/joined.osm.pbf" --no-progress
cp "$dir/test.rail.osm.pbf" "$dir/joined.rail.osm.pbf"
# The record of a rail-only copy that is up to date: the filter and version as they are, then both files' size and time
{ head -n 2 "$dir/test.rail.osm.pbf.filter"
  stat -L -c '%s %.9Y' "$dir/joined.osm.pbf" "$dir/joined.rail.osm.pbf"; } > "$dir/joined.rail.osm.pbf.filter"
! scripts/rail-extract.sh "$dir/joined.osm.pbf" > "$dir/joined.log" 2>&1 || fail "took a file that is not sorted"
[[ "$(grep '^Writing' "$dir/joined.log")" == "Writing $dir/joined.names.osm.pbf" ]] || fail "not only the names due"
grep -q 'not marked as sorted' "$dir/joined.log" || fail "refused for another reason: $(cat "$dir/joined.log")"
[[ ! -e "$dir/joined.names.osm.pbf" ]] || fail "wrote a copy of a file that is not sorted"
echo "rail-extract: OK"
