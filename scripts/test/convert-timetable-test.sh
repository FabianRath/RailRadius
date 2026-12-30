#!/usr/bin/env bash
# Checks scripts/convert-timetable/convert.mjs (#245) on the made-up Vietnam and Bangladesh timetables and OSM
# stations in convert-timetable/. Vietnam: Alpha is found as the station node, not its building or the metro station of
# its name; Bêta as
# OSM's Beta, tone marks ignored; Gamma, abroad, through station-matches.txt, its China time moved onto the feed's
# clock; times past midnight run on past 24:00; T2, whose times run backwards, is left out; the calendar runs every day
# from the compilation's day for 90 days; every trip is CONVERTED. running-days.txt sets a train's days, and a line
# with a last station adds the train's part up to there on other days; a part on a day of its whole train fails. A
# station without a match, or matched far from where the timetable's distances put it, stops the run. Bangladesh: what
# differs is said above its part. Needs Node, unzip and the JDK's jar.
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

# Bangladesh's answers (bangladesh/trains.json): '_' in a name is a space; OSM stations are found through name:en and
# without their "Railway Station" or "Junction"; 12-hour times, past midnight too; the days as given; a hop too long
# for its time, as there are no kilometres, stops the run
bd() {
  node scripts/convert-timetable/convert.mjs bangladesh --input "$fixture/bangladesh" --osm "$1" \
    --matches "$dir/matches.txt" --days "$dir/days.txt" --out "$dir/gtfs_bangladesh.zip"
}
: > "$dir/matches.txt"
bd "$fixture/osm-bangladesh.json" > /dev/null 2> "$dir/err.txt" || fail "Bangladesh stopped: $(cat "$dir/err.txt")"
bdfile() { unzip -p "$dir/gtfs_bangladesh.zip" "$1" | tr -d '\r' | sed 1d; }
expected='701,23:30:00,23:30:00,alpha,1
701,24:05:00,24:10:00,beta-bazar,2
701,25:15:00,25:15:00,gamma,3
702,12:00:00,12:00:00,gamma,1
702,13:00:00,13:00:00,beta-bazar,2'
[[ "$(bdfile stop_times.txt)" == "$expected" ]] || fail "Bangladesh's stop times differ:"$'\n'"$(bdfile stop_times.txt)"
expected='days-0111111,0,1,1,1,1,1,1,20270104,20270404
days-1000000,1,0,0,0,0,0,0,20270104,20270404'
[[ "$(bdfile calendar.txt)" == "$expected" ]] || fail "Bangladesh's calendar differs:"$'\n'"$(bdfile calendar.txt)"
sed 's/23\.6/25.0/' "$fixture/osm-bangladesh.json" > "$dir/far.json"
bd "$dir/far.json" > /dev/null 2> "$dir/err.txt" && fail "a hop too long for its time did not stop the run"
[[ "$(grep -c 'lie 200 km apart' "$dir/err.txt")" == 1 ]] \
  && grep -q 'Beta Bazar – Gamma lie 200 km apart, too far for 65 min at 110 km/h' "$dir/err.txt" \
  || fail "the long hop was not named once: $(cat "$dir/err.txt")"
# One train that takes a minute for a hop another takes an hour for has a wrong time, not a misplaced station; a time
# two hours before the one before it is not one 22 hours after it
mkdir "$dir/bd-odd"
bdodd() {
  sed "s/\"01:00 pm BST\"/\"$1\"/" "$fixture/bangladesh/trains.json" > "$dir/bd-odd/trains.json"
  node scripts/convert-timetable/convert.mjs bangladesh --input "$dir/bd-odd" --osm "$fixture/osm-bangladesh.json" \
    --matches "$dir/matches.txt" --days "$dir/days.txt" --out "$dir/gtfs_odd.zip" > /dev/null 2> "$dir/err.txt" \
    || fail "one odd time stopped the run: $(cat "$dir/err.txt")"
}
bdodd '12:01 pm BST'
bdodd '10:00 am BST'
grep -q 'Left out 702: its times run backwards at Beta Bazar' "$dir/err.txt" \
  || fail "the time out of order was not left out: $(cat "$dir/err.txt")"

# The download asks every number and keeps those a train answers; too few answers leave the last timetable in place
node --input-type=module - "$dir/bd-work" > /dev/null 2> "$dir/err.txt" <<'JS' \
  || fail "Bangladesh's download: $(cat "$dir/err.txt")"
import { bangladesh } from './scripts/convert-timetable/bangladesh.mjs';
const work = process.argv[2];
globalThis.setTimeout = done => done();
let answered = 90;
globalThis.fetch = async (url, { body }) => {
  const running = Number(JSON.parse(body).model) <= 700 + answered;
  const routes = running ? [{ city: 'Alpha', arrival_time: null, departure_time: '01:00 pm BST' }] : [];
  return Response.json({ data: { days: running ? ['Mon'] : [], routes } });
};
const folder = await bangladesh.download(work, false);
const read = () => bangladesh.read(folder).trains.length;
if (read() !== 90) throw new Error(`${read()} trains, not 90`);
answered = 3;
const message = await bangladesh.download(work, true).then(() => 'no error', error => error.message);
if (!message.includes('answered only 3 trains') || read() !== 90) throw new Error(`${message}; ${read()} trains`);
JS

echo "convert-timetable: OK"
