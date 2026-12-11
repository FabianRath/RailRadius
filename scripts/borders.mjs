// The Node step of scripts/borders.sh (#257): writes the Natural Earth countries that have a station, or lie within
// TOLERANCE_METERS of one, as the GeoJSON CountryLocator reads.
// Usage: node scripts/borders.mjs <ne_10m_admin_0_countries.geojson> <stops.txt rows of every feed> <out.geojson>
import fs from 'node:fs';

// StationSanity.COUNTRY_TOLERANCE_METERS, tried as CountryLocator.isNearCountry does: the point and 16 around it
const TOLERANCE_METERS = 5000;
const CIRCLE_POINTS = 16;
const METERS_PER_DEGREE_LATITUDE = 111_320;
// About 11 m, as the file had before (#115): rounding the same way keeps unchanged countries byte-identical
const DECIMALS = 4;
// Natural Earth's ISO_A2 is -99 for France and Norway, ISO_A2_EH has their codes; -99 also marks areas without one
const NO_ISO = '-99';

const [countriesFile, stopsFile, outFile] = process.argv.slice(2);
const countries = JSON.parse(fs.readFileSync(countriesFile, 'utf8')).features
  .filter(feature => feature.properties.ISO_A2_EH !== NO_ISO)
  .map(feature => ({ feature, polygons: polygonsOf(feature.geometry).map(withBox), used: false }));
const stations = stationsOf(fs.readFileSync(stopsFile, 'utf8'));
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

// [lat, lon] of every stop with coordinates; each feed's rows start with its own header line
function stationsOf(text) {
  const result = [];
  let latColumn = -1;
  let lonColumn = -1;
  for (const line of text.replace(/\r/g, '').split('\n')) {
    const fields = csvFields(line.replace(/^﻿/, ''));
    if (fields.includes('stop_lat')) {
      latColumn = fields.indexOf('stop_lat');
      lonColumn = fields.indexOf('stop_lon');
      continue;
    }
    const lat = Number.parseFloat(fields[latColumn]);
    const lon = Number.parseFloat(fields[lonColumn]);
    if (Number.isFinite(lat) && Number.isFinite(lon)) result.push([lat, lon]);
  }
  return result;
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
