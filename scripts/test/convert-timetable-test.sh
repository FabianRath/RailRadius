#!/usr/bin/env bash
# Checks scripts/convert-timetable/convert.mjs (#245) on the made-up Vietnam timetables and OSM stations in
# convert-timetable/: Alpha is found as the station node, not its building or the metro station of its name; Bêta as
# OSM's Beta, tone marks ignored; Gamma, abroad, through station-matches.txt, its China time moved onto the feed's
# clock; times past midnight run on past 24:00; T2, whose times run backwards, is left out; the calendar runs every day
# from the compilation's day for 90 days; every trip is CONVERTED. running-days.txt sets a train's days, and a line
# with a last station adds the train's part up to there on other days; a part on a day of its whole train fails. A
# station without a match, or matched far from where the timetable's distances put it, stops the run. Needs Node,
# unzip and the JDK's jar.
# Usage: scripts/test/convert-timetable-test.sh
source "$(dirname "$0")/lib.sh"
fixture=scripts/test/convert-timetable
convert() {
  node scripts/convert-timetable/convert.mjs vietnam --input "$fixture/timetables" --osm "$fixture/osm.json" \
    --matches "$dir/matches.txt" --days "$dir/days.txt" --out "$dir/gtfs_vietnam.zip"
}

# A source that was only partly unpacked is downloaded again: here the zip has a damaged file, which unzip reports
# after writing the others
mkdir -p "$dir/archive/VietnamRailwayData-main/VNR/timetables"
cp "$fixture/timetables/readme.md" "$dir/archive/VietnamRailwayData-main/VNR/timetables/"
echo DAMAGE-ME > "$dir/archive/VietnamRailwayData-main/zz.txt"
"${JAVA_HOME:+$JAVA_HOME/bin/}jar" --create --no-manifest --no-compress --file "$dir/archive.zip" -C "$dir/archive" .
node --input-type=module - "$dir/archive.zip" "$dir/work" > /dev/null 2> "$dir/err.txt" <<'JS' \
  || fail "a half unpacked source was used again: $(cat "$dir/err.txt")"
import { readFileSync } from 'node:fs';
import { vietnam } from './scripts/convert-timetable/vietnam.mjs';
const [archive, work] = process.argv.slice(2);
const good = readFileSync(archive);
const damaged = Buffer.from(good);
damaged[damaged.indexOf('DAMAGE-ME')] ^= 1;
let downloads = 0;
globalThis.fetch = async () => new Response(downloads++ === 0 ? damaged : good);
const failed = await vietnam.download(work, false).then(() => false, () => true);
await vietnam.download(work, false);
if (!failed || downloads !== 2) throw new Error(`first run failed: ${failed}, downloads: ${downloads}`);
JS

file() { unzip -p "$dir/gtfs_vietnam.zip" "$1" | tr -d '\r'; }
printf 'other;T2;Mo\n' > "$dir/days.txt"
printf 'other;Gamma;node/4\nvietnam;Gamma;node/30;Asia/Shanghai\n' > "$dir/matches.txt"
convert > /dev/null 2> "$dir/err.txt"
grep -q 'Left out T2: its times run backwards at Bêta' "$dir/err.txt" \
  || fail "T2 was not left out: $(cat "$dir/err.txt")"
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
days-1111111,1,1,1,1,1,1,1,20260922,20261221'
[[ "$(file calendar.txt)" == "$expected" ]] || fail "calendar differs:"$'\n'"$(file calendar.txt)"
expected='route_id,service_id,trip_id,trip_short_name,trip_headsign,railradius_quality
T1,days-1111111,T1,T1,Gamma,CONVERTED'
[[ "$(file trips.txt)" == "$expected" ]] || fail "trips differ:"$'\n'"$(file trips.txt)"
grep -q '^vnr,Vietnam Railways,https://dsvn.vn/,Asia/Ho_Chi_Minh,vi$' <(file agency.txt) || fail "agency differs"

printf 'vietnam;T1;Tu,Fr\nvietnam;T1;Mo-Th;Bêta\n' > "$dir/days.txt"
convert > /dev/null 2> "$dir/err.txt" && fail "a part on a day of its whole train did not fail"
grep -q 'T1~beta runs on a day T1 runs too' "$dir/err.txt" || fail "the overlap was not named: $(cat "$dir/err.txt")"
printf 'vietnam;T1;Tu,Fr\nvietnam;T1;Mo,We;Bêta\n' > "$dir/days.txt"
convert > /dev/null 2> "$dir/err.txt"
expected='route_id,service_id,trip_id,trip_short_name,trip_headsign,railradius_quality
T1,days-0100100,T1,T1,Gamma,CONVERTED
T1,days-1010000,T1~beta,T1,Bêta,CONVERTED'
[[ "$(file trips.txt)" == "$expected" ]] || fail "trips with days differ:"$'\n'"$(file trips.txt)"
expected='service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date
days-0100100,0,1,0,0,1,0,0,20260922,20261221
days-1010000,1,0,1,0,0,0,0,20260922,20261221'
[[ "$(file calendar.txt)" == "$expected" ]] || fail "calendar with days differs:"$'\n'"$(file calendar.txt)"
[[ "$(file routes.txt | wc -l)" == 2 ]] || fail "a part got a route of its own"
grep -q '^T1~beta,23:50:00,24:10:00,beta,2$' <(file stop_times.txt) || fail "the part's stop times differ"
# A train without days of its own runs daily, so its part would double it; two parts must not share a day either
printf 'vietnam;T1;Mo,We;Bêta\n' > "$dir/days.txt"
convert > /dev/null 2> "$dir/err.txt" && fail "a part of a daily train did not fail"
grep -q 'T1~beta runs on a day T1 runs too' "$dir/err.txt" \
  || fail "the daily overlap was not named: $(cat "$dir/err.txt")"
printf 'vietnam;T1;Tu\nvietnam;T1;Mo;Bêta\nvietnam;T1;Mo;Gamma\n' > "$dir/days.txt"
convert > /dev/null 2> "$dir/err.txt" && fail "two parts on the same day did not fail"
grep -q 'T1~gamma runs on a day T1 runs too' "$dir/err.txt" \
  || fail "the parts' overlap was not named: $(cat "$dir/err.txt")"
printf 'other;T2;Mo\n' > "$dir/days.txt"

rm "$dir/gtfs_vietnam.zip"
printf 'vietnam;Gamma;node/99;Asia/Shanghai\n' > "$dir/matches.txt"
convert > /dev/null 2> "$dir/err.txt" && fail "a station without OSM element did not stop the run"
grep -q 'vietnam;Gamma: OSM has no node/99' "$dir/err.txt" || fail "the miss was not named: $(cat "$dir/err.txt")"
printf 'vietnam;Gamma;10.5,106.3;Asia/Shanghai\n' > "$dir/matches.txt"
convert > /dev/null 2> "$dir/err.txt" && fail "a station in the wrong place did not stop the run"
grep -q 'Bêta – Gamma lie 1202 km apart, the train runs 70 km' "$dir/err.txt" \
  || fail "the wrong place was not named: $(cat "$dir/err.txt")"
[[ ! -e "$dir/gtfs_vietnam.zip" ]] || fail "a stopped run wrote a zip"
second='{"type": "node", "id": 5, "lat": 21.7, "lon": 105.9, "tags": {"name": "Beta", "railway": "station"}},'
sed "s|\"elements\": \[|&$second|" "$fixture/osm.json" > "$dir/two.json"
printf 'vietnam;Gamma;node/30;Asia/Shanghai\n' > "$dir/matches.txt"
node scripts/convert-timetable/convert.mjs vietnam --input "$fixture/timetables" --osm "$dir/two.json" \
  --matches "$dir/matches.txt" --days "$dir/days.txt" --out "$dir/gtfs_vietnam.zip" > /dev/null 2> "$dir/err.txt" \
  && fail "a name of two stations far apart did not stop the run"
grep -q 'vietnam;Bêta: 2 OSM stations of this name' "$dir/err.txt" \
  || fail "the two stations were not named: $(cat "$dir/err.txt")"

printf 'vietnam;Gamma;node/30;Asia/Shanghai\n' > "$dir/matches.txt"

# A night departure abroad, just after midnight there, is the evening before on the feed's clock: the trip starts that
# day, so it runs a weekday earlier
mkdir "$dir/night"
cp "$fixture/timetables/readme.md" "$dir/night/"
printf 'station,distance,arrive,depart\nGamma,0,00:30,00:30\nBêta,70,02:00,02:00\n' > "$dir/night/T9.csv"
printf 'vietnam;T9;Tu\n' > "$dir/days.txt"
node scripts/convert-timetable/convert.mjs vietnam --input "$dir/night" --osm "$fixture/osm.json" \
  --matches "$dir/matches.txt" --days "$dir/days.txt" --out "$dir/gtfs_night.zip" > /dev/null 2> "$dir/err.txt" \
  || fail "the night train stopped the run: $(cat "$dir/err.txt")"
night() { unzip -p "$dir/gtfs_night.zip" "$1" | tr -d '\r' | sed 1d; }
[[ "$(night stop_times.txt)" == $'T9,23:30:00,23:30:00,gamma,1\nT9,26:00:00,26:00:00,beta,2' ]] \
  || fail "the night train's times differ: $(night stop_times.txt) $(cat "$dir/err.txt")"
[[ "$(night calendar.txt)" == days-1000000,1,0,0,0,0,0,0,* ]] \
  || fail "the night train does not run on Mondays: $(night calendar.txt)"
# A short hop from there to a stop before midnight on the feed's clock stays short
printf 'station,distance,arrive,depart\nGamma,0,00:30,00:30\nBêta,70,23:45,23:45\n' > "$dir/night/T9.csv"
printf 'vietnam;T9;Tu\n' > "$dir/days.txt"
node scripts/convert-timetable/convert.mjs vietnam --input "$dir/night" --osm "$fixture/osm.json" \
  --matches "$dir/matches.txt" --days "$dir/days.txt" --out "$dir/gtfs_night.zip" > /dev/null 2> "$dir/err.txt" \
  || fail "the short night train stopped the run: $(cat "$dir/err.txt")"
[[ "$(night stop_times.txt)" == $'T9,23:30:00,23:30:00,gamma,1\nT9,23:45:00,23:45:00,beta,2' ]] \
  || fail "the short night train's times differ: $(night stop_times.txt)"
printf 'other;T2;Mo\n' > "$dir/days.txt"

echo "convert-timetable: OK"
