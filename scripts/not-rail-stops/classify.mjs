// Which stops of a feed are no rail station and which hops between two rail stations are a metro's, from OSM (#244).
// A stop on an OSM train route is rail; one only on subway, tram, monorail, light rail or funicular routes is not.
// A stop no route names is rail if a railway track (rail, narrow gauge) lies near it, else not: OSM's station tags
// alone misjudge too many (Japanese mappers tag ordinary railways light_rail). A hop between two rail stations is a
// metro's when the two are consecutive on a metro route and share no train route (an express skips stops).
import { railTrips, readRows, streamRows } from '../gtfs-zip.mjs';

const TRAIN_ROUTES = new Set(['train', 'railway']);
const METRO_ROUTES = new Set(['subway', 'monorail', 'tram', 'funicular', 'light_rail']);
const STOP_ROLES = new Set(['stop', 'stop_entry_only', 'stop_exit_only']);
const METRO_TAGS = ['subway', 'monorail', 'tram'];
const RAIL_TRACKS = new Set(['rail', 'narrow_gauge']);
const SIDE_TRACKS = new Set(['yard', 'siding', 'spur', 'crossover']);
const OTHER_USAGE = new Set(['industrial', 'military', 'test']);
// A route stop or OSM station of the stop's name counts within this distance
const NAME_RADIUS_M = 800;
const STATION_RADIUS_M = 600;
const TRACK_RADIUS_M = 60;
const CELL_DEG = 0.01;
const METERS_PER_DEGREE = 111_320;

/**
 * Classifies the feed's rail stops and the hops between kept ones. osm holds Overpass answers: routes (relations with
 * their member nodes and platform ways), stations and tracks. Returns { stops: [{ id, name, cls, basis, routes }],
 * hops: [{ a, b, aName, bName, trips }] }, cls 'rail' or 'metro', basis how it was decided.
 */
export async function classify(zip, osm, feed) {
  const gtfs = await readFeed(zip);
  const routes = osmRoutes(osm.routes, feed);
  const routeGrid = new Grid();
  routes.forEach((route, ri) => route.stops.forEach((stop, i) => routeGrid.add(stop.pos, { ...stop, ri, i })));
  const onRoutes = new Map();
  for (const stop of gtfs.stops.values()) {
    const name = feed.normalizeName(stop.stop_name);
    onRoutes.set(stop.stop_id, routeGrid.near(stop.pos, NAME_RADIUS_M).filter(item => item.names.has(name)));
  }
  const tracks = trackKinds(gtfs.stops, osm, feed);
  const stops = [...gtfs.stops.values()].map(stop => {
    const items = onRoutes.get(stop.stop_id);
    return { id: stop.stop_id, name: stop.stop_name, ...classOf(stop, items, tracks.get(stop.stop_id), feed),
      routes: [...new Set(items.map(item => routes[item.ri].name))].sort() };
  });
  const metro = new Set(stops.filter(stop => stop.cls === 'metro').map(stop => stop.id));
  return { stops, hops: metroHops(gtfs, metro, onRoutes, feed) };
}

function classOf(stop, items, kinds, feed) {
  if (stop.stop_id in feed.railStops || feed.railName?.test(stop.stop_name)) return { cls: 'rail', basis: 'manual' };
  if (feed.metroName?.test(stop.stop_name)) return { cls: 'metro', basis: 'name' };
  if (items.length > 0) return { cls: items.some(item => item.kind === 'train') ? 'rail' : 'metro', basis: 'route' };
  return { cls: kinds.has('rail') ? 'rail' : 'metro', basis: 'track' };
}

// The hops between consecutive kept stops of the feed's trips that are a metro's
function metroHops(gtfs, metro, onRoutes, feed) {
  const trips = new Map();
  for (const sequence of gtfs.sequences.values()) {
    let prev = null;
    for (const stopId of sequence) {
      if (metro.has(stopId)) {
        prev = null;
        continue;
      }
      if (prev !== null && prev !== stopId) {
        const key = [prev, stopId].sort().join('|');
        trips.set(key, (trips.get(key) ?? 0) + 1);
      }
      prev = stopId;
    }
  }
  const pairKey = ([a, b]) => [a, b].sort().join('|');
  const railHops = new Set(feed.railHops.map(pairKey));
  const kindRoutes = (stopId, kind) => onRoutes.get(stopId).filter(item => item.kind === kind);
  const adjacent = (a, b) => {
    const atA = new Set(kindRoutes(a, 'metro').map(item => `${item.ri}:${item.i}`));
    return kindRoutes(b, 'metro').some(item => atA.has(`${item.ri}:${item.i + 1}`) || atA.has(`${item.ri}:${item.i - 1}`));
  };
  const shareTrainRoute = (a, b) => {
    const atA = new Set(kindRoutes(a, 'train').map(item => item.ri));
    return kindRoutes(b, 'train').some(item => atA.has(item.ri));
  };
  const keys = [...trips.keys()].filter(key => {
    const [a, b] = key.split('|');
    return adjacent(a, b) && !shareTrainRoute(a, b) && !railHops.has(key);
  });
  for (const pair of feed.metroHops) {
    const key = pairKey(pair);
    if (!trips.has(key)) console.warn(`  Hand-picked metro hop ${key} is no hop of the feed's trips`);
    else if (!keys.includes(key)) keys.push(key);
  }
  return keys.sort((x, y) => trips.get(y) - trips.get(x)).map(key => {
    const [a, b] = key.split('|');
    return { a, b, aName: gtfs.stops.get(a).stop_name, bName: gtfs.stops.get(b).stop_name, trips: trips.get(key) };
  });
}

// The feed's rail stops and each rail trip's stops in order
async function readFeed(zip) {
  const trips = railTrips(zip);
  const calls = new Map();
  await streamRows(zip, 'stop_times.txt', (fields, column) => {
    const tripId = fields[column('trip_id')];
    if (!trips.has(tripId)) return;
    if (!calls.has(tripId)) calls.set(tripId, []);
    calls.get(tripId).push([Number(fields[column('stop_sequence')]), fields[column('stop_id')]]);
  });
  const sequences = new Map();
  const served = new Set();
  for (const [tripId, tripCalls] of calls) {
    tripCalls.sort((x, y) => x[0] - y[0]);
    sequences.set(tripId, tripCalls.map(call => call[1]));
    tripCalls.forEach(call => served.add(call[1]));
  }
  const stops = new Map(readRows(zip, 'stops.txt').filter(stop => served.has(stop.stop_id))
    .map(stop => [stop.stop_id, { ...stop, pos: [Number(stop.stop_lat), Number(stop.stop_lon)] }]));
  return { stops, sequences };
}

// OSM's rail routes, each with its stops in order: { kind 'train' or 'metro', name, stops: [{ names, pos, kind }] }
function osmRoutes(answer, feed) {
  const elements = new Map();
  for (const element of answer.elements) {
    if (element.type === 'relation') continue;
    const at = element.center ?? element;
    if (at.lat === undefined) continue;
    const tags = element.tags ?? {};
    const names = new Set(['name', 'name:ja'].filter(key => tags[key]).map(key => feed.normalizeName(tags[key])));
    if (names.size > 0) elements.set(`${element.type}/${element.id}`, { names, pos: [at.lat, at.lon], tags });
  }
  const routes = [];
  for (const relation of answer.elements.filter(element => element.type === 'relation')) {
    const name = relation.tags?.name ?? '';
    let kind = relation.tags?.route;
    if (!TRAIN_ROUTES.has(kind) && !METRO_ROUTES.has(kind)) continue;
    if (TRAIN_ROUTES.has(kind) && feed.throughService?.test(name)) kind = 'subway';
    let members = relation.members.filter(member => member.type === 'node' && STOP_ROLES.has(member.role));
    if (members.length < 2) members = relation.members.filter(member => member.role.startsWith('platform'));
    const stops = [];
    for (const member of members) {
      const element = elements.get(`${member.type}/${member.ref}`);
      if (!element) continue;
      const stopKind = TRAIN_ROUTES.has(kind) && !metroTagged(element.tags) ? 'train' : 'metro';
      const last = stops.at(-1);
      if (!last || ![...element.names].some(n => last.names.has(n))) {
        stops.push({ names: element.names, pos: element.pos, kind: stopKind });
      }
    }
    if (stops.length >= 2) routes.push({ kind: TRAIN_ROUTES.has(kind) ? 'train' : 'metro', name, stops });
  }
  return routes;
}

// A stop node of a metro, tram or monorail; train=yes marks one that railway trains share
function metroTagged(tags) {
  return (tags.railway === 'tram_stop' || METRO_TAGS.includes(tags.station) || METRO_TAGS.some(m => tags[m] === 'yes'))
    && tags.train !== 'yes';
}

// Stop ID -> the kinds of track ('rail', 'subway', 'tram', …) near the stop or near an OSM station of its name
function trackKinds(stops, osm, feed) {
  const stations = new Grid();
  for (const element of osm.stations.elements) {
    const at = element.center ?? element;
    if (at.lat === undefined) continue;
    const tags = element.tags ?? {};
    const names = new Set(['name', 'name:ja', 'official_name', 'alt_name'].filter(key => tags[key])
      .map(key => feed.normalizeName(tags[key])));
    stations.add([at.lat, at.lon], { names, pos: [at.lat, at.lon] });
  }
  const segments = new Grid();
  for (const way of osm.tracks.elements) {
    const tags = way.tags ?? {};
    if (SIDE_TRACKS.has(tags.service) || OTHER_USAGE.has(tags.usage)) continue;
    const kind = RAIL_TRACKS.has(tags.railway) ? 'rail' : tags.railway;
    const points = way.geometry ?? [];
    for (let i = 1; i < points.length; i++) {
      const segment = { from: [points[i - 1].lat, points[i - 1].lon], to: [points[i].lat, points[i].lon], kind };
      segments.addTo(new Set([segments.cellOf(segment.from), segments.cellOf(segment.to)]), segment);
    }
  }
  const kinds = new Map();
  for (const stop of stops.values()) {
    const name = feed.normalizeName(stop.stop_name);
    const points = [stop.pos, ...stations.near(stop.pos, STATION_RADIUS_M).filter(s => s.names.has(name)).map(s => s.pos)];
    const found = new Set();
    for (const point of points) {
      for (const segment of segments.candidates(point)) {
        if (!found.has(segment.kind) && segmentDistance(point, segment) <= TRACK_RADIUS_M) found.add(segment.kind);
      }
    }
    kinds.set(stop.stop_id, found);
  }
  return kinds;
}

/** Items by cell of about 1 km, found again near a point. */
class Grid {
  #cells = new Map();

  cellOf([lat, lon]) {
    return `${Math.floor(lat / CELL_DEG)},${Math.floor(lon / CELL_DEG)}`;
  }

  add(pos, item) {
    this.addTo([this.cellOf(pos)], item);
  }

  addTo(cells, item) {
    for (const cell of cells) {
      if (!this.#cells.has(cell)) this.#cells.set(cell, []);
      this.#cells.get(cell).push(item);
    }
  }

  // The items of the point's cell and the eight around it
  candidates([lat, lon]) {
    const x = Math.floor(lat / CELL_DEG);
    const y = Math.floor(lon / CELL_DEG);
    const found = [];
    for (let dx = -1; dx <= 1; dx++) {
      for (let dy = -1; dy <= 1; dy++) found.push(...(this.#cells.get(`${x + dx},${y + dy}`) ?? []));
    }
    return found;
  }

  near(pos, radiusM) {
    return this.candidates(pos).filter(item => distance(pos, item.pos) <= radiusM);
  }
}

function distance([lat1, lon1], [lat2, lon2]) {
  return Math.hypot((lat1 - lat2) * METERS_PER_DEGREE,
    (lon1 - lon2) * METERS_PER_DEGREE * Math.cos(lat1 * Math.PI / 180));
}

// Metres from the point to the segment, on a plane around the point
function segmentDistance([lat, lon], { from, to }) {
  const k = Math.cos(lat * Math.PI / 180) * METERS_PER_DEGREE;
  const ax = (from[1] - lon) * k;
  const ay = (from[0] - lat) * METERS_PER_DEGREE;
  const dx = (to[1] - lon) * k - ax;
  const dy = (to[0] - lat) * METERS_PER_DEGREE - ay;
  const length = dx * dx + dy * dy;
  const u = length === 0 ? 0 : Math.max(0, Math.min(1, -(ax * dx + ay * dy) / length));
  return Math.hypot(ax + u * dx, ay + u * dy);
}
