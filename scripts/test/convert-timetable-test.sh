#!/usr/bin/env bash
# Checks scripts/convert-timetable/convert.mjs (#245) on the made-up Vietnam timetables and OSM stations in
# convert-timetable/: Alpha is found as the station node, not its building or the metro station of its name; Bêta as
# OSM's Beta, tone marks ignored; Gamma, abroad, through station-matches.txt, its China time moved onto the feed's
# clock; times past midnight run on past 24:00; T2, whose times run backwards, is left out; the calendar runs every day
# from the compilation's day for 180 days; every trip is CONVERTED. A station without a match, or matched far from
# where the timetable's distances put it, stops the run. Needs Node, unzip and the JDK's jar.
# Usage: scripts/test/convert-timetable-test.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
fixture=scripts/test/convert-timetable
convert() {
  node scripts/convert-timetable/convert.mjs vietnam --input "$fixture/timetables" --osm "$fixture/osm.json" \
    --matches "$dir/matches.txt" --out "$dir/gtfs_vietnam.zip"
}

fail() { echo "FAIL: $1" >&2; exit 1; }
file() { unzip -p "$dir/gtfs_vietnam.zip" "$1" | tr -d '\r'; }
printf 'other;Gamma;node/4\nvietnam;Gamma;node/30;Asia/Shanghai\n' > "$dir/matches.txt"
convert > /dev/null 2> "$dir/err.txt"
grep -q 'Left out T2: its times run backwards at Bêta' "$dir/err.txt" || fail "T2 was not left out: $(cat "$dir/err.txt")"
expected='stop_id,stop_name,stop_lat,stop_lon,stop_timezone
alpha,Alpha,21.000000,105.800000,
beta,Bêta,21.300000,105.900000,
gamma,Gamma,21.800000,106.300000,Asia/Shanghai'
[[ "$(file stops.txt)" == "$expected" ]] || fail "stops differ:"$'\n'"$(file stops.txt)"
expected='trip_id,arrival_time,departure_time,stop_id,stop_sequence
T1,22:00:00,22:00:00,alpha,1
T1,23:50:00,24:10:00,beta,2
T1,25:30:00,25:30:00,gamma,3'
[[ "$(file stop_times.txt)" == "$expected" ]] || fail "stop times differ:"$'\n'"$(file stop_times.txt)"
expected='service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date
days-1111111,1,1,1,1,1,1,1,20260922,20270321'
[[ "$(file calendar.txt)" == "$expected" ]] || fail "calendar differs:"$'\n'"$(file calendar.txt)"
expected='route_id,service_id,trip_id,trip_short_name,trip_headsign,railradius_quality
T1,days-1111111,T1,T1,Gamma,CONVERTED'
[[ "$(file trips.txt)" == "$expected" ]] || fail "trips differ:"$'\n'"$(file trips.txt)"
grep -q '^vnr,Vietnam Railways,https://dsvn.vn/,Asia/Ho_Chi_Minh,vi$' <(file agency.txt) || fail "agency differs"

rm "$dir/gtfs_vietnam.zip"
printf 'vietnam;Gamma;node/99;Asia/Shanghai\n' > "$dir/matches.txt"
convert > /dev/null 2> "$dir/err.txt" && fail "a station without OSM element did not stop the run"
grep -q 'vietnam;Gamma: OSM has no node/99' "$dir/err.txt" || fail "the miss was not named: $(cat "$dir/err.txt")"
printf 'vietnam;Gamma;10.5,106.3;Asia/Shanghai\n' > "$dir/matches.txt"
convert > /dev/null 2> "$dir/err.txt" && fail "a station in the wrong place did not stop the run"
grep -q 'Bêta – Gamma lie 1202 km apart, the train runs 70 km' "$dir/err.txt" \
  || fail "the wrong place was not named: $(cat "$dir/err.txt")"
[[ ! -e "$dir/gtfs_vietnam.zip" ]] || fail "a stopped run wrote a zip"
echo "convert-timetable: OK"
