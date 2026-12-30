// Finds the OSM station of each station name of a converted timetable (#245), as such timetables have names but no
// positions. A name matches an OSM railway station or halt of the source's country by its name, also in the OSM tags
// of the language the source writes, with tone marks and a leading "Ga " (station) ignored, and OSM's trailing
// "station" or "junction" too. station-matches.txt names the OSM element, or gives a position, for the names that
// find none or several.
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname } from 'node:path';
import { countryArea, overpass } from '../lib/http.mjs';

const QUERY_HEAD = '[out:json][timeout:300];';
// A metro's station, which may share its name with a railway station (Hanoi's metro and VNR at Hà Nội, Yên Viên)
const METRO_STATIONS = new Set(['subway', 'light_rail', 'monorail', 'funicular', 'tram']);
// Elements of one name this close are one station mapped twice, such as a node and its building
const SAME_STATION_M = 1000;
const EARTH_RADIUS_M = 6_371_000;
const ELEMENT = /^(node|way|relation)\/(\d+)$/;
const POSITION = /^(-?\d+(?:\.\d+)?),\s*(-?\d+(?:\.\d+)?)$/;
const OSM_SUFFIX = /( (railway|rail))? (station|junction)$/;

/** The lines of a rules file with fields split by ';', blank lines and # comments left out: [{ line, fields }]. */
export function ruleLines(file) {
  return readFileSync(file, 'utf8').replace(/\r/g, '').split('\n')
    .filter(line => line.trim() !== '' && !line.startsWith('#'))
    .map(line => ({ line, fields: line.split(';').map(field => field.trim()) }));
}

/**
 * The source's lines of the matches file, by station name: { element: 'node/123' } or { lat, lon }, with zone set
 * for a station abroad whose times the source gives in its own zone.
 * Format: source;station name as the source writes it;node/123 (or way/, relation/, or lat,lon)[;IANA time zone]
 */
export function readMatches(file, source) {
  const matches = new Map();
  for (const { line, fields } of ruleLines(file)) {
    const [lineSource, name, target, zone, ...rest] = fields;
    if (!target || rest.length > 0) throw new Error(`Bad line in ${file}: ${line}`);
    if (lineSource !== source) continue;
    const position = POSITION.exec(target);
    if (!position && !ELEMENT.test(target)) throw new Error(`Bad OSM element or position in ${file}: ${line}`);
    if (matches.has(name)) throw new Error(`${source};${name} is twice in ${file}`);
    matches.set(name, { ...(position ? { lat: Number(position[1]), lon: Number(position[2]) } : { element: target }),
      zone: zone || null });
  }
  return matches;
}

/** The Overpass query for the railway stations of the country, plus the elements the matches name. */
export function stationQuery(country, matches) {
  const byType = { node: [], way: [], relation: [] };
  for (const { element } of matches.values()) {
    if (!element) continue;
    const [, type, id] = ELEMENT.exec(element);
    byType[type].push(id);
  }
  const named = Object.entries(byType).filter(([, ids]) => ids.length > 0)
    .map(([type, ids]) => `${type}(id:${ids.join(',')});`).join('');
  return `${QUERY_HEAD}${countryArea(country)}`
    + `(nwr["railway"~"^(station|halt)$"](area.a);${named});out center tags;`;
}

/** Overpass's answer to the query, from the cache file unless refresh is set or the query changed. */
export async function overpassAnswer(query, cacheFile, refresh) {
  if (existsSync(cacheFile) && !refresh) {
    const cached = JSON.parse(readFileSync(cacheFile, 'utf8'));
    if (cached.query === query) return cached.answer;
  }
  console.log('Querying Overpass for the stations');
  const answer = await overpass(query);
  mkdirSync(dirname(cacheFile), { recursive: true });
  writeFileSync(cacheFile, JSON.stringify({ query, answer }));
  return answer;
}

/**
 * The station of each name: { lat, lon, zone, osm } (osm: the element, or 'position' for one from the matches file),
 * and the misses: [{ name, reason }] for the names that need a line in the matches file. nameTags: the OSM tags
 * besides name that hold the source's spelling.
 */
export function matchStations(names, answer, matches, nameTags) {
  const elements = new Map(answer.elements.map(element => [`${element.type}/${element.id}`, element]));
  const byName = new Map();
  for (const element of answer.elements.filter(isRailStation)) {
    for (const key of namesOf(element, nameTags).flatMap(name => [...keysOf(name)])) {
      if (!byName.has(key)) byName.set(key, new Map());
      byName.get(key).set(`${element.type}/${element.id}`, element);
    }
  }
  const stations = new Map();
  const misses = [];
  for (const name of names) {
    const match = matches.get(name);
    if (match?.lat !== undefined) {
      stations.set(name, { lat: match.lat, lon: match.lon, zone: match.zone, osm: 'position' });
      continue;
    }
    if (match) {
      const element = elements.get(match.element);
      if (element) stations.set(name, { ...positionOf(element), zone: match.zone, osm: match.element });
      else misses.push({ name, reason: `OSM has no ${match.element}` });
      continue;
    }
    const candidates = [...(byName.get(normalizeName(name))?.values() ?? [])];
    const chosen = oneStation(candidates);
    if (chosen) {
      stations.set(name, { ...positionOf(chosen), zone: null, osm: `${chosen.type}/${chosen.id}` });
    } else {
      misses.push({ name, reason: candidates.length === 0 ? 'no OSM station of this name'
        : `${candidates.length} OSM stations of this name: `
          + candidates.map(c => `${c.type}/${c.id} (${c.tags.name})`).join(', ') });
    }
  }
  return { stations, misses };
}

/** A name as names are compared: lower case, without tone marks, đ as d and a leading "ga " (station). */
function normalizeName(name) {
  return name.normalize('NFD').replace(/\p{M}/gu, '').replace(/[đĐ]/g, 'd').toLowerCase()
    .replace(/\s+/g, ' ').trim().replace(/^ga /, '');
}

/** A station name as an ID: its normalized form with anything but letters and digits as one '-'. */
export function slugOf(name) {
  return normalizeName(name).replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '');
}

// The keys an OSM name is found by: as it is, and without a trailing "station" or "junction", which a timetable leaves
// out; the timetable's own names keep theirs, as "Bhanga" and "Bhanga Junction" are two stations
function keysOf(osmName) {
  const name = normalizeName(osmName);
  return new Set([name, name.replace(OSM_SUFFIX, '')]);
}

/** The straight-line distance between two stations in metres. */
export function distanceMeters(a, b) {
  const rad = Math.PI / 180;
  const dLat = (b.lat - a.lat) * rad;
  const dLon = (b.lon - a.lon) * rad;
  const h = Math.sin(dLat / 2) ** 2 + Math.cos(a.lat * rad) * Math.cos(b.lat * rad) * Math.sin(dLon / 2) ** 2;
  return 2 * EARTH_RADIUS_M * Math.asin(Math.sqrt(h));
}

function isRailStation(element) {
  const tags = element.tags ?? {};
  return /^(station|halt)$/.test(tags.railway) && !METRO_STATIONS.has(tags.station) && tags.subway !== 'yes'
    && tags['construction:railway'] === undefined;
}

function namesOf(element, nameTags) {
  const { tags } = element;
  return [tags.name, ...nameTags.map(tag => tags[tag]), tags.official_name, ...(tags.alt_name?.split(';') ?? [])]
    .filter(Boolean);
}

// The one station the candidates are: all of them close together, a node preferred (the station's point, not its
// building); none if there are none or they lie apart
function oneStation(candidates) {
  if (candidates.length === 0) return null;
  const first = positionOf(candidates[0]);
  if (candidates.some(candidate => distanceMeters(first, positionOf(candidate)) > SAME_STATION_M)) return null;
  return candidates.find(candidate => candidate.type === 'node') ?? candidates[0];
}

function positionOf(element) {
  return element.type === 'node' ? { lat: element.lat, lon: element.lon }
    : { lat: element.center.lat, lon: element.center.lon };
}
