// The Node step of scripts/borders.sh (#257): writes the Natural Earth countries that have a station, or lie within
// TOLERANCE_METERS of one, as the GeoJSON CountryLocator reads. Stations are the stops rail trips call at and their
// parent stations, as the loader keeps them (#263): other stops, such as ferry piers placed in the Sahara, a bus stop
// in Greenland or stops with latitude and longitude swapped, would add countries without a station.
// Usage: node scripts/borders.mjs <ne_10m_admin_0_countries.geojson> <out.geojson> <gtfs zip...>
import { execFileSync, spawn } from 'node:child_process';
import fs from 'node:fs';
import readline from 'node:readline';

// CountryLocator.COUNTRY_TOLERANCE_METERS, tried at the point and 16 points around it
const TOLERANCE_METERS = 5000;
const CIRCLE_POINTS = 16;
const METERS_PER_DEGREE_LATITUDE = 111_320;
// About 11 m, as the file had before (#115): rounding the same way keeps unchanged countries byte-identical
const DECIMALS = 4;
// Natural Earth's ISO_A2 is -99 for France and Norway, ISO_A2_EH has their codes; -99 also marks areas without one
const NO_ISO = '-99';

// stops.txt and trips.txt of the largest feeds are far beyond Node's default 1 MB
const MAX_FILE_BYTES = 1 << 30;
// RailTripReader.isRail: rail (2), extended rail types 100–106 and suburban railway (109)
const GTFS_ROUTE_TYPE_RAIL = 2;
const EXTENDED_RAIL_TYPE_MIN = 100;
const EXTENDED_RAIL_TYPE_MAX = 106;
const SUBURBAN_RAILWAY_TYPE = 109;

const [countriesFile, outFile, ...zips] = process.argv.slice(2);
const countries = JSON.parse(fs.readFileSync(countriesFile, 'utf8')).features
  .filter(feature => feature.properties.ISO_A2_EH !== NO_ISO)
  .map(feature => ({ feature, polygons: polygonsOf(feature.geometry).map(withBox), used: false }));
const stations = [];
for (const zip of zips) {
  const served = await servedStopIds(zip, railTripIds(zip));
  const stops = stationsOf(readEntry(zip, 'stops.txt'), served);
  console.log(`${zip}: ${stops.length} rail stations`);
  for (const stop of stops) stations.push(stop);
}
for (const [lat, lon] of stations) {
  for (const [pointLat, pointLon] of pointsNear(lat, lon)) {
    for (const country of countries) {
      if (!country.used && country.polygons.some(polygon => contains(polygon, pointLat, pointLon))) {
        country.used = true;
      }
    }
  }
}
const used = countries.filter(country => country.used);
fs.writeFileSync(outFile, JSON.stringify({
  type: 'FeatureCollection',
  features: used.map(({ feature }) => ({
    type: 'Feature',
    properties: { iso: feature.properties.ISO_A2_EH },
    geometry: { type: 'MultiPolygon', coordinates: polygonsOf(feature.geometry).map(rounded) },
  })),
}));
console.log(`${used.length} countries from ${stations.length} stations: `
  + used.map(({ feature }) => feature.properties.ISO_A2_EH).sort().join(' '));

function polygonsOf(geometry) {
  return geometry.type === 'Polygon' ? [geometry.coordinates] : geometry.coordinates;
}

function rounded(polygon) {
  return polygon.map(ring => ring.map(point => point.map(degrees => Number(degrees.toFixed(DECIMALS)))));
}

function withBox(rings) {
  const lons = rings[0].map(point => point[0]);
  const lats = rings[0].map(point => point[1]);
  return { rings, minLon: Math.min(...lons), maxLon: Math.max(...lons), minLat: Math.min(...lats),
    maxLat: Math.max(...lats) };
}

// Even-odd ray casting over all rings, as CountryLocator does, so a point in a hole is outside
function contains(polygon, lat, lon) {
  if (lat < polygon.minLat || lat > polygon.maxLat || lon < polygon.minLon || lon > polygon.maxLon) return false;
  let inside = false;
  for (const ring of polygon.rings) {
    for (let i = 0, j = ring.length - 1; i < ring.length; j = i++) {
      const [lonI, latI] = ring[i];
      const [lonJ, latJ] = ring[j];
      if ((latI > lat) !== (latJ > lat) && lon < (lonJ - lonI) * (lat - latI) / (latJ - latI) + lonI) {
        inside = !inside;
      }
    }
  }
  return inside;
}

function pointsNear(lat, lon) {
  const latRadius = TOLERANCE_METERS / METERS_PER_DEGREE_LATITUDE;
  const lonRadius = latRadius / Math.cos(lat * Math.PI / 180);
  const points = [[lat, lon]];
  for (let i = 0; i < CIRCLE_POINTS; i++) {
    const angle = 2 * Math.PI * i / CIRCLE_POINTS;
    points.push([lat + latRadius * Math.sin(angle), lon + lonRadius * Math.cos(angle)]);
  }
  return points;
}

// Trip IDs of the feed's rail routes; a route without route_type counts as rail, as in the loader
function railTripIds(zip) {
  const railRoutes = new Set(rowsOf(readEntry(zip, 'routes.txt'))
    .filter(route => route.route_type === undefined || route.route_type === '' || isRail(Number(route.route_type)))
    .map(route => route.route_id));
  return new Set(rowsOf(readEntry(zip, 'trips.txt'))
    .filter(trip => railRoutes.has(trip.route_id))
    .map(trip => trip.trip_id));
}

function isRail(routeType) {
  return routeType === GTFS_ROUTE_TYPE_RAIL || routeType === SUBURBAN_RAILWAY_TYPE
    || (routeType >= EXTENDED_RAIL_TYPE_MIN && routeType <= EXTENDED_RAIL_TYPE_MAX);
}

// The stop IDs that rail trips call at, streamed: the largest feeds' stop times are gigabytes
async function servedStopIds(zip, railTrips) {
  const unzip = spawn('unzip', ['-p', zip, entryOf(zip, 'stop_times.txt')], { stdio: ['ignore', 'pipe', 'inherit'] });
  const exited = new Promise((resolve, reject) => unzip.on('close', code => code === 0 ? resolve()
    : reject(new Error(`unzip ${zip} stop_times.txt: exit ${code}`))));
  const ids = new Set();
  let tripColumn = -1;
  let stopColumn = -1;
  for await (const line of readline.createInterface({ input: unzip.stdout, crlfDelay: Infinity })) {
    const fields = (line.includes('"') ? csvFields(line) : line.split(',')).map(field => field.trim());
    if (stopColumn < 0) {
      const header = fields.map(field => field.replace(/^\uFEFF/, ''));
      tripColumn = header.indexOf('trip_id');
      stopColumn = header.indexOf('stop_id');
      if (tripColumn < 0 || stopColumn < 0) throw new Error(`${zip}: stop_times.txt lacks trip_id or stop_id`);
      continue;
    }
    if (railTrips.has(fields[tripColumn])) ids.add(fields[stopColumn]);
  }
  await exited;
  return ids;
}

// The zip entry of a GTFS file, which some feeds keep in a folder (Austria), as GtfsCsvReader.findEntry finds it
function entryOf(zip, fileName) {
  const entry = execFileSync('unzip', ['-Z1', zip], { encoding: 'utf8' }).split(/\r?\n/)
    .find(name => name === fileName || name.endsWith('/' + fileName));
  if (!entry) throw new Error(`${zip} has no ${fileName}`);
  return entry;
}

// [lat, lon] of every stop of one feed's stops.txt with coordinates that is served or a served stop's parent
function stationsOf(text, served) {
  const stops = rowsOf(text);
  const parents = new Set(stops.filter(stop => served.has(stop.stop_id)).map(stop => stop.parent_station));
  const result = [];
  for (const stop of stops) {
    if (!served.has(stop.stop_id) && !parents.has(stop.stop_id)) continue;
    const lat = Number.parseFloat(stop.stop_lat);
    const lon = Number.parseFloat(stop.stop_lon);
    if (Number.isFinite(lat) && Number.isFinite(lon)) result.push([lat, lon]);
  }
  return result;
}

function readEntry(zip, fileName) {
  return execFileSync('unzip', ['-p', zip, entryOf(zip, fileName)], { encoding: 'utf8', maxBuffer: MAX_FILE_BYTES });
}

// The rows of a CSV file as objects keyed by its header
function rowsOf(text) {
  const lines = text.replace(/\r/g, '').split('\n').filter(line => line.trim() !== '').map(csvFields);
  const header = lines.shift().map(field => field.replace(/^\uFEFF/, ''));
  return lines.map(fields => Object.fromEntries(header.map((name, i) => [name, fields[i]])));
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
