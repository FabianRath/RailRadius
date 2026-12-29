#!/usr/bin/env bash
# Checks scripts/not-rail-stops/generate.mjs (#244) on gtfs-mini's testjapan feed and the made-up OSM routes in
# not-rail-stops/: Japan Metro One and Two lie on the metro route only, so they get stop rules; D–E is a hop of the
# metro branch and D and E share no train route, so it gets an edge rule; the stations on train routes get none.
# A second run replaces the feed's block instead of adding another. Needs Node and the JDK's jar.
# Usage: scripts/test/not-rail-stops-test.sh
source "$(dirname "$0")/lib.sh"
# The JDK's jar makes the zip, as Git Bash on Windows usually has no zip
"${JAVA_HOME:+$JAVA_HOME/bin/}jar" --create --no-manifest --file "$dir/gtfs_testjapan.zip" -C backend/src/test/resources/gtfs-mini/testjapan .
cp -r scripts/test/not-rail-stops "$dir/osm"
printf '# Rules\nother;agency;Kept\n' > "$dir/not-rail.txt"
generate() {
  node scripts/not-rail-stops/generate.mjs testjapan --country JP --zip "$dir/gtfs_testjapan.zip" --osm "$dir/osm" \
    --rules "$dir/not-rail.txt" > /dev/null
}

generate
rules=$(grep '^testjapan;' "$dir/not-rail.txt")
expected='testjapan;stop;JM1
testjapan;stop;JM2
testjapan;edge;JD|JE'
[[ "$rules" == "$expected" ]] || fail "rules differ:"$'\n'"$rules"
grep -q '^other;agency;Kept$' "$dir/not-rail.txt" || fail "the other rules were lost"
before=$(cat "$dir/not-rail.txt")
generate
[[ "$(cat "$dir/not-rail.txt")" == "$before" ]] || fail "a second run changed the file"

# The rail trips are the loader's: route-types.txt makes Malaysia's KTMB trams (type 0) commuter trains, which the
# scripts read the zips with (scripts/gtfs-zip.mjs)
mkdir "$dir/types"
printf 'route_id,agency_id,route_type\nK,ktmb,0\nT,other,0\n' > "$dir/types/routes.txt"
printf 'route_id,service_id,trip_id\nK,s,komuter\nT,s,tram\n' > "$dir/types/trips.txt"
"${JAVA_HOME:+$JAVA_HOME/bin/}jar" --create --no-manifest --file "$dir/gtfs_malaysia.zip" -C "$dir/types" .
trips=$(node --input-type=module -e "import { railTrips } from './scripts/gtfs-zip.mjs';
console.log([...railTrips(process.argv[1]).keys()].join())" "$dir/gtfs_malaysia.zip")
[[ "$trips" == komuter ]] || fail "rail trips of a feed with a route type rule: '$trips', not 'komuter'"
echo "not-rail-stops: OK"
