// The admin landscape's MapLibre style (#349): the painted relief draped over the height tiles, with water, borders,
// tracks and station names from the map's tiles on top. DOM-free, so node --test can import it.
import { MAP_GLYPHS_URL, MAP_TILES_URL } from './config.js';
import { TILE_SIZE, heightScale } from './landscape-field.js';

export const LANDSCAPE_PROTOCOL = 'landscape';
export const HEIGHT_SOURCE = 'heights';
// Height tiles hold no more detail than the grid's cells of about 1 km
const HEIGHT_MAX_ZOOM = 9;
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

/** [z, x, y] of a height tile's URL. */
export function heightTileOf(url) {
    return url.split('://')[1].split('/').map(Number);
}

/** The canvas source of a painted relief, covering bounds ([[west, south], [east, north]]). */
export function reliefSource(canvas, [[west, south], [east, north]]) {
    return { type: 'canvas', canvas, animate: false,
        coordinates: [[west, north], [east, north], [east, south], [west, south]] };
}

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
 * relief: a canvas covering bounds; colours by name: land, water, rail, … The stations and tracks may follow later, by
 * trackData and stationData.
 */
export function landscapeStyle({ stations = [], stretches = [], bounds, relief, colours }) {
    const heightOf = heightScale(stations);
    return {
        version: 8,
        glyphs: MAP_GLYPHS_URL,
        sky: { 'sky-color': colours.sky, 'horizon-color': colours.horizon, 'fog-color': colours.horizon,
            'sky-horizon-blend': 0.6 },
        sources: {
            base: { type: 'vector', url: MAP_TILES_URL },
            [HEIGHT_SOURCE]: { type: 'raster-dem', tiles: [`${LANDSCAPE_PROTOCOL}://{z}/{x}/{y}`], tileSize: TILE_SIZE,
                maxzoom: HEIGHT_MAX_ZOOM, encoding: 'terrarium' },
            relief: reliefSource(relief, bounds),
            tracks: { type: 'geojson', data: trackData(stretches, heightOf) },
            stations: { type: 'geojson', data: stationData(stations, heightOf), buffer: STATION_TILE_BUFFER_PX },
        },
        layers: [
            { id: 'land', type: 'background', paint: { 'background-color': colours.land } },
            { id: 'relief', type: 'raster', source: 'relief', paint: { 'raster-fade-duration': 0 } },
            { id: 'water', type: 'fill', source: 'base', 'source-layer': 'water',
                paint: { 'fill-color': colours.water, 'fill-opacity': WATER_OPACITY } },
            { id: 'tracks', type: 'line', source: 'tracks',
                paint: { 'line-color': colours.rail, 'line-opacity': 0.55,
                    'line-width': ['interpolate', ['linear'], ['get', 'height'], 0, 0.4, 1, 2.2] } },
            { id: 'borders', type: 'line', source: 'base', 'source-layer': 'boundary',
                filter: ['all', ['==', ['get', 'admin_level'], 2], ['!=', ['get', 'maritime'], 1]],
                paint: { 'line-color': colours.border, 'line-width': 1.6, 'line-dasharray': [4, 2] } },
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
