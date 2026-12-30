// Converts a timetable that is not GTFS into gtfs_<source>.zip, which the backend's loader reads like any feed (#245).
// Downloads the source into backend/data/converted/<source>/ when missing (--refresh: again), finds each station in
// OSM (stations.mjs, with station-matches.txt for the names it can't find), sets the running days that
// running-days.txt gives (running-days.mjs) and writes the zip into the GTFS folder (gtfs.mjs). A station it can't
// find, or finds in the wrong place, stops the run: add or fix its line in station-matches.txt. Run it again when the
// source is updated, or when the feed alert mail says the feed's trains end (the source counts as current for a set
// number of days after its last update), then reload the GTFS.
// Usage: node scripts/convert-timetable/convert.mjs <source> [--refresh]
//   tests: --input <the source's timetable folder> --osm <Overpass answer> --matches <file> --days <file> --out <zip>
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { parseArgs } from 'node:util';
import { buildFeed, currentUntil, distanceErrors, writeZip } from './gtfs.mjs';
import { applyRunningDays, readRunningDays } from './running-days.mjs';
import { matchStations, overpassAnswer, readMatches, stationQuery } from './stations.mjs';
import { bangladesh } from './bangladesh.mjs';
import { vietnam } from './vietnam.mjs';

const SOURCES = { bangladesh, vietnam };

const { positionals: [name], values: options } = parseArgs({ allowPositionals: true, options: {
  refresh: { type: 'boolean' }, input: { type: 'string' }, osm: { type: 'string' }, matches: { type: 'string' },
  days: { type: 'string' }, out: { type: 'string' },
} });
const source = SOURCES[name];
if (!source) {
  console.error(`Usage: convert.mjs <source> [--refresh]; sources: ${Object.keys(SOURCES).join(', ')}`);
  process.exit(1);
}
const workDir = join('backend/data/converted', name);
const out = options.out ?? `backend/data/gtfs/gtfs_${name}.zip`;
const matches = readMatches(options.matches ?? 'scripts/convert-timetable/station-matches.txt', name);

const timetable = applyRunningDays(source.read(options.input ?? await source.download(workDir, options.refresh)),
  readRunningDays(options.days ?? 'scripts/convert-timetable/running-days.txt', name));
const names = [...new Set(timetable.trains.flatMap(train => train.stops.map(stop => stop.name)))];
const answer = options.osm ? JSON.parse(readFileSync(options.osm, 'utf8'))
  : await overpassAnswer(stationQuery(source.country, matches), join(workDir, 'osm-stations.json'), options.refresh);
const { stations, misses } = matchStations(names, answer, matches, source.nameTags);
if (misses.length > 0) {
  console.error(`${misses.length} stations need a line in station-matches.txt:`);
  for (const miss of misses) console.error(`  ${name};${miss.name}: ${miss.reason}`);
  process.exit(1);
}
const errors = distanceErrors(timetable, stations, source.maxKmh);
if (errors.length > 0) {
  console.error('Stations found in the wrong place: fix them in station-matches.txt');
  for (const error of errors) console.error(`  ${error}`);
  process.exit(1);
}
const { files, skipped } = buildFeed(source, timetable, stations);
for (const trip of skipped) console.error(`Left out ${trip.id}: ${trip.reason}`);
writeZip(files, out);
const until = currentUntil(source, timetable);
console.log(`Wrote ${out}: ${files['trips.txt'].length - 1} trips,${files['stops.txt'].length - 1} stations, `
  + `compiled ${timetable.sourceDate}, current until ${until}`);
if (until < new Date().toISOString().slice(0, 10)) {
  console.error(`The source has not been updated since ${timetable.sourceDate}: its trains count as expired`);
}
