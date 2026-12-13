// The Node step of scripts/borders.sh (#257): writes the Natural Earth countries that have a station, or lie within
// TOLERANCE_METERS of one, as the GeoJSON CountryLocator reads. Stations are the stops rail trips call at and their
// parent stations, as the loader keeps them (#263): other stops, such as ferry piers placed in the Sahara, a bus stop
// in Greenland or stops with latitude and longitude swapped, would add countries without a station.
// Usage: node scripts/borders.mjs <ne_10m_admin_0_countries.geojson> <out.geojson> <gtfs zip...>
import fs from 'node:fs';
import { railTrips, readRows, streamRows } from './gtfs-zip.mjs';

// CountryLocator.COUNTRY_TOLERANCE_METERS, tried at the point and 16 points around it
const TOLERANCE_METERS = 5000;
const CIRCLE_POINTS = 16;
const METERS_PER_DEGREE_LATITUDE = 111_320;
// About 11 m, as the file had before (#115): rounding the same way keeps unchanged countries byte-identical
const DECIMALS = 4;
// Natural Earth's ISO_A2 is -99 for France and Norway, ISO_A2_EH has their codes; -99 also marks areas without one
const NO_ISO = '-99';

const [countriesFile, outFile, ...zips] = process.argv.slice(2);
const countries = JSON.parse(fs.readFileSync(countriesFile, 'utf8')).features
  .filter(feature => feature.properties.ISO_A2_EH !== NO_ISO)
  .map(feature => ({ feature, polygons: polygonsOf(feature.geometry).map(withBox), used: false }));
const stations = [];
for (const zip of zips) {
  const served = await servedStopIds(zip, railTrips(zip));
  const stops = stationsOf(readRows(zip, 'stops.txt'), served);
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

// The stop IDs that rail trips call at
async function servedStopIds(zip, railTrips) {
  const ids = new Set();
  await streamRows(zip, 'stop_times.txt', (fields, column) => {
    if (railTrips.has(fields[column('trip_id')])) ids.add(fields[column('stop_id')]);
  });
  return ids;
}

// [lat, lon] of every stop of one feed's stops.txt with coordinates that is served or a served stop's parent
function stationsOf(stops, served) {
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
