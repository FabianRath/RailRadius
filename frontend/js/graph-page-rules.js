// The rules of the graph page (#466): its network, address, colours and gestures. DOM-free, for node --test.
import { adjacencyOf, degreesOf } from './network-embedding.js';
import { neighbourhood, zoomAt } from './network-graph-rules.js';

export const DEFAULT_LINKS_AWAY = 3;
// Around the worst station of 16,000 in Germany and its neighbours, 5 links are 5,400 stations and 2.5 s of layout on
// a computer, several times that on a phone; 6 links are 7,200 stations and 3.5 s (decisions.md)
export const MAX_LINKS_AWAY = 5;

// Around the station the page opens at by itself lie about this many at the default links away, give or take the
// tolerance: enough for a network, few enough to read (#491)
const OPENING_STATIONS = 200;
const OPENING_TOLERANCE = 0.25;

const STATION_PARAM = 'from';
const VIEW_PARAM = 'view';
const WHOLE_VIEW = 'whole';
// The query, without its "?", of the page at the whole network
export const WHOLE_QUERY = `${VIEW_PARAM}=${WHOLE_VIEW}`;
// A country linked to another weighs far more against sharing its colour than one a country further away
const NEIGHBOUR_WEIGHT = 1000;
const SECOND_NEIGHBOUR_WEIGHT = 10;

export function clampLinksAway(value) {
    const links = Math.round(Number(value));
    return Math.min(MAX_LINKS_AWAY, Math.max(1, Number.isFinite(links) ? links : DEFAULT_LINKS_AWAY));
}

/** The answer of /api/graph as the page's network: the stations as objects, the links with degrees and neighbours. */
export function parseGraph({ stations, links, version }) {
    const edges = Int32Array.from(links);
    const degrees = degreesOf(stations.length, edges);
    return {
        stations: stations.map(([id, name, country]) => ({ id, name, country })),
        indexOfId: new Map(stations.map(([id], index) => [id, index])),
        edges, degrees, adjacency: adjacencyOf(degrees, edges), version,
    };
}

/**
 * The positions of /api/graph/layout's answer, or null if they belong to another graph than the page's, as after a
 * reload of the timetables.
 */
export function layoutPositions({ graph, positions }, version, stationCount) {
    return graph === version && positions.length === 2 * stationCount ? Float32Array.from(positions) : null;
}

/**
 * Where the page opens when no station is asked for: the country's station with the most links among those with about
 * OPENING_STATIONS around them. In a network too small for that, about as many as its largest surroundings will do.
 * The best-linked station of all for a country without stations.
 */
export function openingStation({ stations, degrees, adjacency }, country) {
    const byLinks = [...stations.keys()].sort((a, b) => degrees[b] - degrees[a]);
    const atHome = country ? byLinks.filter(node => stations[node].country === country) : [];
    const counted = [];
    // Most links first, so the first that fits is the answer and the others' surroundings are never counted
    for (const node of atHome) {
        const around = neighbourhood(adjacency, node, DEFAULT_LINKS_AWAY).nodes.length;
        if (Math.abs(around - OPENING_STATIONS) <= OPENING_TOLERANCE * OPENING_STATIONS) return node;
        counted.push({ node, around });
    }
    const largest = Math.max(...counted.map(({ around }) => around));
    const enough = (1 - OPENING_TOLERANCE) * Math.min(OPENING_STATIONS, largest);
    return counted.find(({ around }) => around >= enough)?.node ?? byLinks[0];
}

/** The station the address asks for, or null. */
export function stationOfAddress(search) {
    return new URLSearchParams(search).get(STATION_PARAM) || null;
}

/** Whether the address asks for the whole network. */
export function asksForWhole(search) {
    return new URLSearchParams(search).get(VIEW_PARAM) === WHOLE_VIEW;
}

/** The query, without its "?", of the page at a station; stop IDs are full of colons, which it may hold as they are. */
export function queryOfStation(id) {
    return new URLSearchParams({ [STATION_PARAM]: id }).toString().replaceAll('%3A', ':');
}

/**
 * The index of a link's station ID, also of one its feed has changed since (#424), which fetchStation(id) resolves;
 * undefined for an unknown one.
 */
export async function linkedIndex(id, indexOfId, fetchStation) {
    if (indexOfId.has(id)) return indexOfId.get(id);
    try {
        return indexOfId.get((await fetchStation(id)).id);
    } catch (error) {
        console.warn('No station for the linked ID:', error);
        return undefined;
    }
}

/**
 * A colour from 0 to colourCount - 1 for each country of the network, worked out from the whole of it, so it stays
 * while the visitor moves around: countries with links between them differ, and where colours are left, countries two
 * apart too. Countries with many stations choose first.
 */
export function countryColours({ stations, edges }, colourCount) {
    const counts = new Map();
    for (const { country } of stations) {
        if (country) counts.set(country, (counts.get(country) ?? 0) + 1);
    }
    const linked = linkedCountries(stations, edges, counts.keys());
    const colourOf = new Map();
    const uses = new Array(colourCount).fill(0);
    const ranked = [...counts.keys()].sort((a, b) => counts.get(b) - counts.get(a) || a.localeCompare(b));
    for (const country of ranked) {
        const cost = [...uses];
        for (const neighbour of linked.get(country)) {
            if (colourOf.has(neighbour)) cost[colourOf.get(neighbour)] += NEIGHBOUR_WEIGHT;
            for (const second of linked.get(neighbour)) {
                if (second !== country && colourOf.has(second)) cost[colourOf.get(second)] += SECOND_NEIGHBOUR_WEIGHT;
            }
        }
        const colour = cost.indexOf(Math.min(...cost));
        colourOf.set(country, colour);
        uses[colour]++;
    }
    return colourOf;
}

function linkedCountries(stations, edges, countries) {
    const linked = new Map([...countries].map(country => [country, new Set()]));
    for (let link = 0; link < edges.length; link += 2) {
        const from = stations[edges[link]].country;
        const to = stations[edges[link + 1]].country;
        if (!from || !to || from === to) continue;
        linked.get(from).add(to);
        linked.get(to).add(from);
    }
    return linked;
}

/** The countries among `nodes` with their colour and number of stations, most first; null for an unknown country. */
export function countriesShown(stations, nodes, colourOf, otherColour) {
    const counts = new Map();
    for (const node of nodes) counts.set(stations[node].country, (counts.get(stations[node].country) ?? 0) + 1);
    return [...counts]
        .map(([country, count]) => ({ country, count, colour: colourOf.get(country) ?? otherColour }))
        .sort((a, b) => b.count - a.count || String(a.country).localeCompare(String(b.country)));
}

/**
 * The legend's `entries`, most stations first, cut to the `limit` largest and the rest, with the stations of the rest
 * and how many countries they are (an entry of an unknown country is none). A rest of one is shown as it is.
 */
export function shortLegend(entries, limit) {
    if (entries.length <= limit + 1) return { top: entries, rest: [], restCountries: 0, restStations: 0 };
    const rest = entries.slice(limit);
    return {
        top: entries.slice(0, limit), rest,
        restCountries: rest.filter(entry => entry.country !== null).length,
        restStations: rest.reduce((sum, entry) => sum + entry.count, 0),
    };
}

/**
 * The view after two fingers moved from `before` to `after` (each two points): zoomed by how far they spread or closed,
 * around the point between them, which it follows.
 */
export function pinchedView(view, before, after, minScale, maxScale) {
    const middle = ([a, b]) => ({ x: (a.x + b.x) / 2, y: (a.y + b.y) / 2 });
    const spread = ([a, b]) => Math.max(1, Math.hypot(a.x - b.x, a.y - b.y));
    const from = middle(before);
    const to = middle(after);
    const zoomed = zoomAt(view, from.x, from.y, spread(after) / spread(before), minScale, maxScale);
    return { ...zoomed, offsetX: zoomed.offsetX + to.x - from.x, offsetY: zoomed.offsetY + to.y - from.y };
}
