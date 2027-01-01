// The landscape's MapLibre style (#349, #465): the relief's painted tiles draped over the height tiles, with water and
// borders from the base map's tiles, tracks and station names on top. DOM-free, so node --test can import it.
import { MAP_GLYPHS_URL } from './config.js';
import { TILE_SIZE } from './landscape-field.js';

export const LANDSCAPE_PROTOCOL = 'landscape';
export const HEIGHT_SOURCE = 'heights';
export const RELIEF_SOURCE = 'relief';
export const BASE_SOURCE = 'base';
// The base map's two layers of water, apart for the terrain's sake (only the sea and lakes lie flat), drawn alike
export const WATER_LAYERS = ['water', 'river_pond'];
// Height tiles hold no more detail than the grid's cells of about 1 km
const HEIGHT_MAX_ZOOM = 9;
// Colours and contours are painted finer than that: the map's closest view stretches these tiles twofold only (#536)
const RELIEF_MAX_ZOOM = 11;
const RELIEF_EXAGGERATION = 2.6;
// Below this zoom the mountains grow, doubling per zoom level up to MAX_GROWTH, or all of Europe would look flat
const GROWTH_ZOOM = 6.2;
const MAX_GROWTH = 4;
const WATER_OPACITY = 0.75;
// As map-base's point sources: MapLibre's 128 px around each tile cost 80 MB with Europe's 33,000 stations
const STATION_TILE_BUFFER_PX = 1;
// A station is named once it is the busiest for this many km around; the km below zoom 4, then pairs of zoom and km
const NAMED_FROM_KM = [190, 4, 120, 5, 70, 6, 38, 7, 18, 8, 8, 9, 0];

/** MapLibre's terrain exaggeration for the height slider's factor at a zoom; 0 is flat. */
export function exaggerationAt(height, zoom) {
    return RELIEF_EXAGGERATION * height * Math.max(1, Math.min(MAX_GROWTH, 2 ** (GROWTH_ZOOM - zoom)));
}

/** Straight down with north up; MapLibre leaves a fraction of a degree behind some gestures. */
export function isFromAbove({ pitch, bearing }) {
    return Math.abs(pitch) < 0.5 && Math.abs(bearing) < 0.5;
}

/**
 * Where a press of the compass button turns the view { pitch, bearing } to: from above with north up, and from there
 * back to `before`, the view the last press left, else to `opening`. Returns { to, before } for the next press.
 */
export function nextView(view, before, opening) {
    if (isFromAbove(view)) return { to: before ?? opening, before };
    return { to: { pitch: 0, bearing: 0 }, before: view };
}

/** The tile a URL of the style asks for, { relief, z, x, y }: of the painted relief, else of the heights. */
export function tileOf(url) {
    const [source, z, x, y] = url.split('://')[1].split('/');
    return { relief: source === RELIEF_SOURCE, z: Number(z), x: Number(x), y: Number(y) };
}

const tilesOf = source => [`${LANDSCAPE_PROTOCOL}://${source}/{z}/{x}/{y}`];

/** The data of the style's tracks, as high as heightOf says for their trains per day. */
export function trackData(stretches, heightOf) {
    return collection(stretches.map(({ points, trainsPerDay }) =>
        feature({ type: 'LineString', coordinates: points }, { height: heightOf(trainsPerDay) })));
}

/** The data of the style's station names. */
export function stationData(stations, heightOf) {
    return collection(stations.map(station => feature(
        { type: 'Point', coordinates: [station.longitude, station.latitude] },
        { name: station.name, height: heightOf(station.trainsPerDay), aloneKm: station.aloneKm })));
}

/**
 * The layers of the base map's tiles, which join the style once BASE_SOURCE is there, so that the relief does not wait
 * for it: each as [layer, the id of the layer it goes under].
 */
export function baseLayers(colours) {
    const layer = (id, type, sourceLayer, paint) =>
        ({ id, type, source: BASE_SOURCE, 'source-layer': sourceLayer, paint });
    return [
        ...WATER_LAYERS.map(id =>
            [layer(id, 'fill', id, { 'fill-color': colours.water, 'fill-opacity': WATER_OPACITY }), 'tracks']),
        [layer('borders', 'line', 'country',
            { 'line-color': colours.border, 'line-width': 1.6, 'line-dasharray': [4, 2] }), 'names'],
    ];
}

/**
 * Colours by name: land, water, rail, … The base map follows later, as baseLayers, and so do the tracks and stations,
 * as trackData and stationData.
 */
export function landscapeStyle({ colours }) {
    return {
        version: 8,
        glyphs: MAP_GLYPHS_URL,
        // A theme's colours at once: the terrain keeps what it drew in the middle of a fade, as the relief's new tiles
        // can arrive before the fade ends
        transition: { duration: 0 },
        sky: { 'sky-color': colours.sky, 'horizon-color': colours.horizon, 'fog-color': colours.horizon,
            'sky-horizon-blend': 0.6 },
        sources: {
            [HEIGHT_SOURCE]: { type: 'raster-dem', tiles: tilesOf(HEIGHT_SOURCE), tileSize: TILE_SIZE,
                maxzoom: HEIGHT_MAX_ZOOM, encoding: 'terrarium' },
            [RELIEF_SOURCE]: { type: 'raster', tiles: tilesOf(RELIEF_SOURCE), tileSize: TILE_SIZE,
                maxzoom: RELIEF_MAX_ZOOM },
            tracks: { type: 'geojson', data: collection([]) },
            stations: { type: 'geojson', data: collection([]), buffer: STATION_TILE_BUFFER_PX },
        },
        layers: [
            { id: 'land', type: 'background', paint: { 'background-color': colours.land } },
            { id: 'relief', type: 'raster', source: RELIEF_SOURCE, paint: { 'raster-fade-duration': 0 } },
            { id: 'tracks', type: 'line', source: 'tracks',
                paint: { 'line-color': colours.rail, 'line-opacity': 0.55,
                    'line-width': ['interpolate', ['linear'], ['get', 'height'], 0, 0.4, 1, 2.2] } },
            { id: 'names', type: 'symbol', source: 'stations',
                filter: ['>=', ['get', 'aloneKm'], ['step', ['zoom'], ...NAMED_FROM_KM]],
                layout: {
                    'text-field': ['get', 'name'], 'text-font': ['Noto Sans Regular'],
                    'text-size': ['interpolate', ['linear'], ['get', 'height'], 0.1, 11, 1, 17],
                    'text-anchor': 'bottom', 'text-offset': [0, -0.5],
                    'symbol-sort-key': ['-', ['get', 'height']],
                },
                paint: { 'text-color': colours.label, 'text-halo-color': colours.labelHalo, 'text-halo-width': 1.6 } },
        ],
    };
}

function collection(features) {
    return { type: 'FeatureCollection', features };
}

function feature(geometry, properties) {
    return { type: 'Feature', geometry, properties };
}
