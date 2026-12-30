// Builds the GTFS files of a converted timetable (#245) and zips them, so the backend's loader reads it like any feed.
// Times: a timetable gives clock times without days, so a time earlier than the one before it is on the next day; a
// station abroad whose times are in its own zone (station-matches.txt) is moved onto the feed's clock, as GTFS times
// are all in the agency's zone. Days: a train without running days, from its source or running-days.mjs, runs every
// day. The calendar runs from the day the source was compiled for the days the source counts as current (#241: a
// source without dates repeats its weekday pattern over real dates); once that has passed the loader takes the feed as
// expired, and the feed alert mail warns of it beforehand like of any feed's end. Every trip is marked CONVERTED
// (DataQuality, #259).
import { execFileSync } from 'node:child_process';
import { mkdtempSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { csvField } from '../gtfs-zip.mjs';
import { distanceMeters, slugOf } from './stations.mjs';

const SECONDS_PER_MINUTE = 60;
const SECONDS_PER_HOUR = 3600;
const SECONDS_PER_DAY = 86_400;
const MS_PER_DAY = 86_400_000;
// GtfsTime's overnight rule: a time this much earlier than the one before is on the next day; less is an error
const OVERNIGHT_MIN_SECONDS = 60 * SECONDS_PER_MINUTE;
// No train goes this long without a time: a longer step is a time out of order that the overnight rule took for the
// next day's
const MAX_STEP_SECONDS = 12 * 60 * SECONDS_PER_MINUTE;
const EVERY_DAY = [true, true, true, true, true, true, true];
const WEEKDAYS = ['monday', 'tuesday', 'wednesday', 'thursday', 'friday', 'saturday', 'sunday'];
const GTFS_ROUTE_TYPE_RAIL = 2;
// RailTripReader.QUALITY_COLUMN
const QUALITY_COLUMN = 'railradius_quality';
const QUALITY = 'CONVERTED';
// A hop's straight line may exceed the timetable's distance by this much: a station's OSM point is not its km post
const DISTANCE_SLACK_KM = 5;
const METERS_PER_KM = 1000;

/**
 * The GTFS files of the timetable, by file name, each a list of rows with the header first, and the trains left out
 * with why: { files, skipped: [{ id, reason }] }.
 * source: { agency: { id, name, url, timezone, lang }, publisher: { name, url }, currentDays }
 * timetable: { sourceDate: 'YYYY-MM-DD', trains: [{ number, id? (the trip ID, else the number),
 *   days?: [7 booleans, Monday first], stops: [{ name, km?, arrival: 'HH:MM', departure: 'HH:MM' }] }] }
 * stations: station name -> { lat, lon, zone } (zone null: the agency's)
 */
export function buildFeed(source, timetable, stations) {
  const stopIds = stopIdsOf(stations);
  const { trips, skipped } = timedTrips(source, timetable, stations);
  const services = new Map(trips.map(({ days }) => [serviceIdOf(days), days]));
  const served = new Set(trips.flatMap(({ train }) => train.stops.map(stop => stop.name)));
  // One route per train number, named by its first trip: a train's whole run comes before its parts
  const routes = new Map();
  for (const { train } of trips) {
    if (!routes.has(train.number)) routes.set(train.number, `${train.stops[0].name} – ${train.stops.at(-1).name}`);
  }
  const start = timetable.sourceDate;
  const end = currentUntil(source, timetable);
  const files = {
    'agency.txt': [['agency_id', 'agency_name', 'agency_url', 'agency_timezone', 'agency_lang'],
      [source.agency.id, source.agency.name, source.agency.url, source.agency.timezone, source.agency.lang]],
    'feed_info.txt': [['feed_publisher_name', 'feed_publisher_url', 'feed_lang', 'feed_start_date', 'feed_end_date',
      'feed_version'],
    [source.publisher.name, source.publisher.url, source.agency.lang, gtfsDate(start), gtfsDate(end), start]],
    'stops.txt': [['stop_id', 'stop_name', 'stop_lat', 'stop_lon', 'stop_timezone'],
      ...[...stations].filter(([name]) => served.has(name)).map(([name, station]) => [stopIds.get(name), name,
        station.lat.toFixed(6), station.lon.toFixed(6), station.zone ?? ''])],
    'routes.txt': [['route_id', 'agency_id', 'route_short_name', 'route_long_name', 'route_type'],
      ...[...routes].map(([number, longName]) => [number, source.agency.id, number, longName,
        String(GTFS_ROUTE_TYPE_RAIL)])],
    'trips.txt': [['route_id', 'service_id', 'trip_id', 'trip_short_name', 'trip_headsign', QUALITY_COLUMN],
      ...trips.map(({ train, id, days }) => [train.number, serviceIdOf(days), id, train.number,
        train.stops.at(-1).name, QUALITY])],
    'stop_times.txt': [['trip_id', 'arrival_time', 'departure_time', 'stop_id', 'stop_sequence'],
      ...trips.flatMap(({ train, id, times }) => train.stops.map((stop, i) => [id,
        gtfsTime(times[i].arrival), gtfsTime(times[i].departure), stopIds.get(stop.name), String(i + 1)]))],
    'calendar.txt': [['service_id', ...WEEKDAYS, 'start_date', 'end_date'],
      ...[...services].map(([id, days]) => [id, ...days.map(runs => (runs ? '1' : '0')), gtfsDate(start),
        gtfsDate(end)])],
  };
  return { files, skipped };
}

// Each train with its stops' times, those without usable times apart: { trips, skipped }
function timedTrips(source, timetable, stations) {
  const feedOffset = offsetMinutes(source.agency.timezone, timetable.sourceDate);
  const skipped = [];
  const trips = [];
  for (const train of timetable.trains) {
    const { error, times, startsDayBefore } = tripTimes(train, stations, feedOffset, timetable.sourceDate);
    const id = train.id ?? train.number;
    if (error) {
      skipped.push({ id, reason: error });
      continue;
    }
    const days = train.days ?? EVERY_DAY;
    trips.push({ train, id, times, days: startsDayBefore ? days.map((_, i) => days[(i + 1) % days.length]) : days });
  }
  return { trips, skipped };
}

/** The last day the source counts as current: its calendar's end. */
export function currentUntil(source, timetable) {
  return addDays(timetable.sourceDate, source.currentDays);
}

/** Writes the files as a GTFS zip, through a .part file so a failed run leaves no half zip. Needs the JDK's jar. */
export function writeZip(files, zip) {
  const dir = mkdtempSync(join(tmpdir(), 'convert-timetable-'));
  try {
    for (const [name, rows] of Object.entries(files)) {
      writeFileSync(join(dir, name), rows.map(row => row.map(csvField).join(',')).join('\n') + '\n');
    }
    const jar = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'jar') : 'jar';
    rmSync(`${zip}.part`, { force: true });
    execFileSync(jar, ['--create', '--no-manifest', '--file', `${zip}.part`, '-C', dir, '.']);
    renameSync(`${zip}.part`, zip);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

// Each station's stop ID: its name without tone marks, as a slug, stable while the source spells it the same
function stopIdsOf(stations) {
  const ids = new Map();
  const names = new Map();
  for (const name of stations.keys()) {
    const id = slugOf(name);
    if (names.has(id)) throw new Error(`"${name}" and "${names.get(id)}" get the same stop ID ${id}`);
    names.set(id, name);
    ids.set(name, id);
  }
  return ids;
}

/**
 * The pairs of neighbouring stations that lie farther apart than a train can run between them, which only a station
 * found in the wrong place causes, each once: ['A – B lie 80 km apart, the train runs 12 km']. The run is the
 * timetable's distance or, where it gives none, what maxKmh covers in the longest time any train takes between the two
 * (one train's wrong time is not a misplaced station), which holds for a source in one time zone.
 */
export function distanceErrors(timetable, stations, maxKmh) {
  const hops = timetable.trains.flatMap(train => train.stops.slice(1).map((to, i) => [train.stops[i], to]));
  const longest = longestHops(hops);
  const errors = new Map();
  for (const [from, to] of hops) {
    const measured = from.km !== undefined && to.km !== undefined;
    const pair = pairOf(from, to);
    // Without a distance, a pair no train takes any time between can't be judged: such a train is left out as broken
    if (!measured && !(maxKmh && longest.get(pair) > 0)) continue;
    const runKm = measured ? to.km - from.km : maxKmh * longest.get(pair) / SECONDS_PER_HOUR;
    const straightKm = distanceMeters(stations.get(from.name), stations.get(to.name)) / METERS_PER_KM;
    if (straightKm > runKm + DISTANCE_SLACK_KM && !errors.has(pair)) {
      errors.set(pair, `${from.name} – ${to.name} lie ${Math.round(straightKm)} km apart, `
        + (measured ? `the train runs ${runKm} km`
          : `too far for ${longest.get(pair) / SECONDS_PER_MINUTE} min at ${maxKmh} km/h`));
    }
  }
  return [...errors.values()];
}

// Each pair's longest time in seconds, in either direction; times running backwards count as none
function longestHops(hops) {
  const longest = new Map();
  for (const [from, to] of hops) {
    let seconds = clockSeconds(to.arrival) - clockSeconds(from.departure);
    if (seconds < -OVERNIGHT_MIN_SECONDS) seconds += SECONDS_PER_DAY;
    const pair = pairOf(from, to);
    longest.set(pair, Math.max(longest.get(pair) ?? 0, seconds));
  }
  return longest;
}

function pairOf(from, to) {
  return [from.name, to.name].sort().join('|');
}

// { times, startsDayBefore }: each stop's arrival and departure in seconds on the feed's clock from the trip's first
// day, or { error }
function tripTimes(train, stations, feedOffset, date) {
  const times = [];
  let previous = null;
  let startsDayBefore = false;
  const onClock = (clock, stop) => {
    const zone = stations.get(stop.name).zone;
    const shift = zone ? (feedOffset - offsetMinutes(zone, date)) * SECONDS_PER_MINUTE : 0;
    let seconds = clockSeconds(clock) + shift;
    if (previous === null) {
      // GTFS has no time before its service day's start: such a trip starts on the day before
      startsDayBefore = seconds < 0;
      if (startsDayBefore) seconds += SECONDS_PER_DAY;
      previous = seconds;
    }
    while (seconds < previous - OVERNIGHT_MIN_SECONDS) seconds += SECONDS_PER_DAY;
    if (seconds < previous || seconds - previous > MAX_STEP_SECONDS) return null;
    previous = seconds;
    return seconds;
  };
  for (const stop of train.stops) {
    const arrival = onClock(stop.arrival, stop);
    const departure = arrival === null ? null : onClock(stop.departure, stop);
    if (departure === null) return { error: `its times run backwards at ${stop.name}` };
    times.push({ arrival, departure });
  }
  return { times, startsDayBefore };
}

function clockSeconds(clock) {
  const match = /^(\d{1,2}):(\d{2})(?::(\d{2}))?$/.exec(clock);
  if (!match) throw new Error(`Not a time: ${clock}`);
  return (Number(match[1]) * 60 + Number(match[2])) * SECONDS_PER_MINUTE + Number(match[3] ?? 0);
}

// The zone's offset from UTC in minutes on the date
function offsetMinutes(zone, date) {
  const name = new Intl.DateTimeFormat('en-US', { timeZone: zone, timeZoneName: 'longOffset' })
    .formatToParts(new Date(`${date}T12:00:00Z`)).find(part => part.type === 'timeZoneName').value;
  const match = /GMT([+-])(\d{2}):(\d{2})/.exec(name);
  return match ? (match[1] === '-' ? -1 : 1) * (Number(match[2]) * 60 + Number(match[3])) : 0;
}

function serviceIdOf(days) {
  return `days-${days.map(runs => (runs ? '1' : '0')).join('')}`;
}

function gtfsTime(seconds) {
  const two = n => String(n).padStart(2, '0');
  return `${two(Math.floor(seconds / 3600))}:${two(Math.floor(seconds / 60) % 60)}:${two(seconds % 60)}`;
}

function addDays(date, days) {
  return new Date(Date.parse(`${date}T00:00:00Z`) + days * MS_PER_DAY).toISOString().slice(0, 10);
}

function gtfsDate(date) {
  return date.replace(/-/g, '');
}
