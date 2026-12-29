// Reads GTFS zips for the Node scripts (borders.mjs, not-rail-stops), with unzip, as the backend's loader would, and
// writes CSV fields as GTFS files take them.
import { execFileSync, spawn } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { basename } from 'node:path';
import readline from 'node:readline';

// stops.txt and trips.txt of the largest feeds are far beyond Node's default 1 MB
const MAX_FILE_BYTES = 1 << 30;
// RailTripReader.isRail: rail (2), extended rail types 100–106 and suburban railway (109)
const GTFS_ROUTE_TYPE_RAIL = 2;
const EXTENDED_RAIL_TYPE_MIN = 100;
const EXTENDED_RAIL_TYPE_MAX = 106;
const SUBURBAN_RAILWAY_TYPE = 109;
// The route types a feed gets wrong, as RouteTypes reads them: source;agency_id;route_type;fixed route_type
const ROUTE_TYPE_RULES = new URL('../backend/src/main/resources/route-types.txt', import.meta.url);

function isRail(routeType) {
  return routeType === GTFS_ROUTE_TYPE_RAIL || routeType === SUBURBAN_RAILWAY_TYPE
    || (routeType >= EXTENDED_RAIL_TYPE_MIN && routeType <= EXTENDED_RAIL_TYPE_MAX);
}

// The types the zip's source has wrong, by 'agency_id;route_type'
function fixedTypes(zip) {
  const source = basename(zip).replace(/^gtfs_|\.zip$/g, '');
  return new Map(readFileSync(ROUTE_TYPE_RULES, 'utf8').split('\n')
    .map(line => line.trim().split(';').map(field => field.trim()))
    .filter(fields => fields[0] === source)
    .map(([, agencyId, routeType, fixed]) => [`${agencyId};${Number(routeType)}`, Number(fixed)]));
}

/** The IDs of the feed's rail trips; a route without route_type counts as rail, as in the loader. */
export function railTrips(zip) {
  const fixed = fixedTypes(zip);
  const typeOf = route => fixed.get(`${route.agency_id ?? ''};${Number(route.route_type)}`) ?? Number(route.route_type);
  const routes = new Set(readRows(zip, 'routes.txt')
    .filter(route => !route.route_type || isRail(typeOf(route)))
    .map(route => route.route_id));
  return new Set(readRows(zip, 'trips.txt').filter(trip => routes.has(trip.route_id)).map(trip => trip.trip_id));
}

/** The rows of a GTFS file as objects keyed by its header. */
export function readRows(zip, fileName) {
  const text = execFileSync('unzip', ['-p', zip, entryOf(zip, fileName)],
    { encoding: 'utf8', maxBuffer: MAX_FILE_BYTES });
  const lines = text.replace(/\r/g, '').split('\n').filter(line => line.trim() !== '').map(csvFields);
  const header = lines.shift().map(field => field.replace(/^\uFEFF/, ''));
  return lines.map(fields => Object.fromEntries(header.map((name, i) => [name, fields[i]])));
}

/**
 * The rows of a GTFS file as arrays, with the header's column index of each name, streamed: the largest feeds' stop
 * times are gigabytes. Calls onRow(fields, column) for each row.
 */
export async function streamRows(zip, fileName, onRow) {
  const unzip = spawn('unzip', ['-p', zip, entryOf(zip, fileName)], { stdio: ['ignore', 'pipe', 'inherit'] });
  const exited = new Promise((resolve, reject) => unzip.on('close', code => code === 0 ? resolve()
    : reject(new Error(`unzip ${zip} ${fileName}: exit ${code}`))));
  let column = null;
  for await (const line of readline.createInterface({ input: unzip.stdout, crlfDelay: Infinity })) {
    if (line.trim() === '') continue;
    const fields = line.includes('"') ? csvFields(line) : line.split(',').map(field => field.trim());
    if (column === null) {
      // The fields are trimmed, which also takes a BOM off the first
      column = name => fields.indexOf(name);
      continue;
    }
    onRow(fields, column);
  }
  await exited;
}

// The zip entry of a GTFS file, which some feeds keep in a folder (Austria), as GtfsCsvReader.findEntry finds it
function entryOf(zip, fileName) {
  const entry = execFileSync('unzip', ['-Z1', zip], { encoding: 'utf8' }).split(/\r?\n/)
    .find(name => name === fileName || name.endsWith('/' + fileName));
  if (!entry) throw new Error(`${zip} has no ${fileName}`);
  return entry;
}

export function csvField(value) {
  return /[",\n]/.test(value) ? `"${value.replace(/"/g, '""')}"` : value;
}

function csvFields(line) {
  const fields = [];
  let field = '';
  let quoted = false;
  for (let i = 0; i < line.length; i++) {
    const c = line[i];
    if (quoted && c === '"' && line[i + 1] === '"') {
      field += '"';
      i++;
    } else if (c === '"') {
      quoted = !quoted;
    } else if (c === ',' && !quoted) {
      fields.push(field.trim());
      field = '';
    } else {
      field += c;
    }
  }
  fields.push(field.trim());
  return fields;
}
