// The base map under our data: land, water, borders, countries and cities, and the rail on it, from tiles of our own
// (#482) whose layers hold only what is drawn here, so none of them needs a filter. A plain base map without clutter,
// in the page's colours. DOM-free, so node --test can import it.
import { MAP_GLYPHS_URL } from './config.js';
import { getLanguage } from './i18n.js';
import { cssVar } from './util.js';

// MapLibre gives each GeoJSON tile the points up to 128 px beyond its edges too, on every zoom level, and draws none of
// them: a point's dot, kernel or name comes from the tile its anchor lies in. 1, not 0: a point that rounds onto a
// tile's right or lower edge is dropped there and reaches its neighbour only through the buffer
const POINT_TILE_BUFFER_PX = 1;
const BASE_SOURCE = 'base';
// The licences require both
const ATTRIBUTION = '<a href="https://www.openmaptiles.org/" target="_blank">&copy; OpenMapTiles</a> '
    + 'Data from <a href="https://www.openstreetmap.org/copyright" target="_blank">OpenStreetMap</a>';
// Our own rail-only tiles (#93)
export const RAIL_TILES_LAYER = 'rail-tiles';
const RAIL_TILES_SOURCE_LAYER = 'rail';
// Light rail, tram, subway and lines under construction (#129): trains run on some of it, so journeys may follow it,
// but most of it carries trams and metros we have no trains for. Thin, dashed and faint, under the rail
const RAIL_TILES_MINOR_LAYER = 'rail-tiles-minor';
const IS_MINOR = ['==', ['get', 'rank'], 'minor'];
const RAIL_TILES_MINOR_WIDTH_PX = ['interpolate', ['exponential', 1.4], ['zoom'], 8, 0.5, 12, 1, 16, 2];
const RAIL_TILES_MINOR_DASH = [3, 2];
const RAIL_TILES_MINOR_OPACITY = 0.5;
// Line width by zoom and rank (main, branch, other running track)
const RAIL_TILES_WIDTH_PX = ['interpolate', ['exponential', 1.4], ['zoom'],
    4, ['match', ['get', 'rank'], 'main', 0.7, 0.4],
    8, ['match', ['get', 'rank'], 'main', 1.6, 'branch', 1.1, 0.7],
    12, ['match', ['get', 'rank'], 'main', 3, 'branch', 2.2, 1.4],
    16, 4];
// The track of OSM train routes that no timetable of ours covers (#247): over the rail, dashed in a colour of its own,
// wide enough that the dashes hide the rail line under them
export const UNTIMED_LAYER = 'rail-tiles-untimed';
const UNTIMED_SOURCE_LAYER = 'untimed';
const UNTIMED_WIDTH_PX = ['interpolate', ['exponential', 1.4], ['zoom'], 4, 1.2, 8, 2.2, 12, 3.6, 16, 5];
const UNTIMED_DASH = [2, 1.5];

const ROUND_LINE = { 'line-cap': 'round', 'line-join': 'round' };
const STATE_BORDER_PAINT = { 'line-blur': 0.4, 'line-dasharray': [2, 2],
    'line-width': ['interpolate', ['exponential', 1.3], ['zoom'], 3, 1, 22, 15] };
const COUNTRY_BORDER_PAINT = { 'line-blur': ['interpolate', ['linear'], ['zoom'], 0, 0.4, 22, 4],
    'line-width': ['interpolate', ['exponential', 1.1], ['zoom'], 3, 1, 22, 20] };
const LABEL = { 'text-font': ['Noto Sans Regular'], 'text-transform': 'uppercase' };
const CITY_LABEL = { ...LABEL, 'text-anchor': ['step', ['zoom'], 'left', 8, 'center'], 'text-justify': 'left',
    'text-offset': [0.5, 0.2] };
const CITY_HALO = { 'text-halo-width': 1, 'text-halo-blur': 1 };
const COUNTRY_HALO = { 'text-halo-width': 1.4 };

const LAND = { 'background-color': '--map-land' };
const WATER_FILL = { 'fill-color': '--map-water' };
const ICE_FILL = { 'fill-color': '--map-land' };
const BORDER = { 'line-color': '--map-boundary' };
const RAIL = { 'line-color': '--map-rail' };
const NAME = { 'text-color': '--map-label', 'text-halo-color': '--map-label-halo' };
// Each layer's colours, as paint property and token
const COLORS = {
    background: LAND,
    water: WATER_FILL,
    river_pond: WATER_FILL,
    ice_shelf: ICE_FILL,
    glacier: ICE_FILL,
    waterway: { 'line-color': '--map-water' },
    state: BORDER,
    country: BORDER,
    country_sea: BORDER,
    [RAIL_TILES_MINOR_LAYER]: RAIL,
    [RAIL_TILES_LAYER]: RAIL,
    [UNTIMED_LAYER]: { 'line-color': '--map-untimed' },
    city: NAME,
    city_large: NAME,
    country_minor: NAME,
    country_major: NAME
};

/** The data of a GeoJSON source that shows nothing yet. */
export const EMPTY_COLLECTION = { type: 'FeatureCollection', features: [] };

/** An empty GeoJSON source for points; options are added to it, as MapLibre's addSource takes them. */
export function pointSource(options) {
    return { type: 'geojson', data: EMPTY_COLLECTION, buffer: POINT_TILE_BUFFER_PX, ...options };
}

export function pointFeature(lon, lat, properties) {
    return { type: 'Feature', geometry: { type: 'Point', coordinates: [lon, lat] }, properties };
}

/**
 * The page's MapLibre style, from the server's TileJSON of the base map's tiles and of the rail tiles (null while it
 * has none). origin is the page's, and colorOf(token) answers a token's colour.
 */
export function boardStyle({ base, rail }, origin, colorOf) {
    const layers = [...groundLayers(), ...(rail ? railLayers() : []), ...labelLayers()];
    return {
        version: 8,
        glyphs: MAP_GLYPHS_URL,
        sources: {
            [BASE_SOURCE]: baseSource(base, origin),
            ...(rail && { [RAIL_TILES_LAYER]: tileSource(rail, origin) })
        },
        layers: layers.map(layer => ({ ...layer, paint: { ...layer.paint, ...colorsOf(layer.id, colorOf) } }))
    };
}

/** The MapLibre source of the base map's tiles, with their credit, from the server's TileJSON of them. */
export function baseSource(tileJson, origin) {
    return { ...tileSource(tileJson, origin), attribution: ATTRIBUTION };
}

// MapLibre needs absolute tile URLs and the backend gives site paths; joined as text, since new URL() would escape the
// {z}/{x}/{y} placeholders
function tileSource({ tiles, minzoom, maxzoom, bounds }, origin) {
    return { type: 'vector', tiles: tiles.map(path => origin + path), minzoom, maxzoom, bounds };
}

function colorsOf(id, colorOf) {
    return Object.fromEntries(Object.entries(COLORS[id]).map(([property, token]) => [property, colorOf(token)]));
}

/** What lies under the rail: each layer of the tiles that is not a name. */
function groundLayers() {
    return [
        { id: 'background', type: 'background' },
        baseLayer('water', 'fill', { paint: { 'fill-antialias': false } }),
        // Rivers and ponds are apart from the sea and the lakes for the landscape's sake, and look the same here
        baseLayer('river_pond', 'fill', { paint: { 'fill-antialias': false } }),
        baseLayer('ice_shelf', 'fill', { maxzoom: 8, paint: { 'fill-opacity': 0.7 } }),
        baseLayer('glacier', 'fill',
            { maxzoom: 8, paint: { 'fill-opacity': ['interpolate', ['linear'], ['zoom'], 0, 1, 8, 0.5] } }),
        baseLayer('waterway', 'line'),
        baseLayer('state', 'line', { layout: ROUND_LINE, paint: STATE_BORDER_PAINT }),
        baseLayer('country', 'line', { layout: ROUND_LINE, paint: COUNTRY_BORDER_PAINT }),
        baseLayer('country_sea', 'line', { layout: ROUND_LINE, paint: COUNTRY_BORDER_PAINT })
    ];
}

/** Rail as solid lines, as the tiles join OSM's short ways per tile, and over it the lines without timetable dashed. */
function railLayers() {
    const line = (id, sourceLayer, rest) =>
        ({ id, type: 'line', source: RAIL_TILES_LAYER, 'source-layer': sourceLayer, ...rest });
    return [
        line(RAIL_TILES_MINOR_LAYER, RAIL_TILES_SOURCE_LAYER, { filter: IS_MINOR,
            paint: { 'line-width': RAIL_TILES_MINOR_WIDTH_PX, 'line-dasharray': RAIL_TILES_MINOR_DASH,
                'line-opacity': RAIL_TILES_MINOR_OPACITY } }),
        line(RAIL_TILES_LAYER, RAIL_TILES_SOURCE_LAYER, { filter: ['!', IS_MINOR], layout: ROUND_LINE,
            paint: { 'line-width': RAIL_TILES_WIDTH_PX } }),
        line(UNTIMED_LAYER, UNTIMED_SOURCE_LAYER,
            { paint: { 'line-width': UNTIMED_WIDTH_PX, 'line-dasharray': UNTIMED_DASH } })
    ];
}

// The last is placed first, so a country's name wins a collision with a city's
function labelLayers() {
    // A name in another language than English is there only where it is another one
    const text = ['coalesce', ['get', `name:${getLanguage()}`], ['get', 'name']];
    const label = (id, maxzoom, layout, paint) =>
        baseLayer(id, 'symbol', { maxzoom, layout: { 'text-field': text, ...layout }, paint });
    return [
        label('city', 14, { ...CITY_LABEL, 'text-size': 10 }, CITY_HALO),
        label('city_large', 12, { ...CITY_LABEL, 'text-size': 14 }, CITY_HALO),
        label('country_minor', 8,
            { ...LABEL, 'text-size': ['interpolate', ['linear'], ['zoom'], 0, 10, 6, 12] }, COUNTRY_HALO),
        label('country_major', 6,
            { ...LABEL, 'text-size': ['interpolate', ['exponential', 1.4], ['zoom'], 0, 10, 3, 12, 4, 14] },
            COUNTRY_HALO)
    ];
}

/** A style layer that draws the tiles' layer of its name. */
function baseLayer(id, type, rest) {
    return { id, type, source: BASE_SOURCE, 'source-layer': id, ...rest };
}

/** Re-reads the base map's and the rail's colours from the CSS variables. */
export function applyBoardColors(map) {
    for (const id of Object.keys(COLORS).filter(layer => map.getLayer(layer))) {
        Object.entries(colorsOf(id, cssVar)).forEach(([property, value]) => map.setPaintProperty(id, property, value));
    }
}

export function setPaint(map, layerIds, property, value) {
    for (const id of layerIds) map.setPaintProperty(id, property, value);
}
