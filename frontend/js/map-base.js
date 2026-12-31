// The base map under our data: OpenFreeMap's style without its clutter, recoloured with the page's tokens, and the
// rail drawn on it.
import { MAP_GLYPHS_URL } from './config.js';
import { withLatinLabels } from './map-labels.js';
import { railTileSource } from './rail-tiles.js';
import { cssVar } from './util.js';

const RAILWAY_MIN_ZOOM = 8;
// MapLibre gives each GeoJSON tile the points up to 128 px beyond its edges too, on every zoom level, and draws none of
// them: a point's dot, kernel or name comes from the tile its anchor lies in. 1, not 0: a point that rounds onto a
// tile's right or lower edge is dropped there and reaches its neighbour only through the buffer
const POINT_TILE_BUFFER_PX = 1;
// Roads, buildings, towns and water names compete with the coloured dots; land, water, borders, country names and
// cities stay for orientation
const CLUTTER_LAYERS = new RegExp('^(road|highway|aeroway|building|railway_.*dashline|water_name|landuse_residential'
    + '|landcover_wood|landuse_park|place_(other|suburb|village|town|state))');
const LAND_FILL_LAYERS = ['landcover_ice_shelf', 'landcover_glacier'];
const OSM_RAIL_LAYERS = ['railway', 'railway_minor', 'railway_transit'];
// Our own rail-only tiles (#93), drawn in place of the OpenFreeMap layers, which start only at z8
export const RAIL_TILES_LAYER = 'rail-tiles';
// Light rail, tram, subway and lines under construction (#129): trains run on some of it, so journeys may follow it,
// but most of it carries trams and metros we have no trains for. Thin, dashed and faint, under the rail
const RAIL_TILES_MINOR_LAYER = 'rail-tiles-minor';
const RAIL_TILES_MINOR_RANK = 'minor';
const RAIL_TILES_MINOR_WIDTH_PX = ['interpolate', ['exponential', 1.4], ['zoom'], 8, 0.5, 12, 1, 16, 2];
const RAIL_TILES_MINOR_DASH = [3, 2];
const RAIL_TILES_MINOR_OPACITY = 0.5;
const RAIL_TILES_SOURCE_LAYER = 'rail';
// The track of OSM train routes that no timetable of ours covers (#247): over the rail, dashed in a colour of its own,
// wide enough that the dashes hide the rail line under them
export const UNTIMED_LAYER = 'rail-tiles-untimed';
const UNTIMED_SOURCE_LAYER = 'untimed';
const UNTIMED_WIDTH_PX = ['interpolate', ['exponential', 1.4], ['zoom'], 4, 1.2, 8, 2.2, 12, 3.6, 16, 5];
const UNTIMED_DASH = [2, 1.5];
const RAIL_LAYERS = [...OSM_RAIL_LAYERS, RAIL_TILES_MINOR_LAYER, RAIL_TILES_LAYER];
// Line width by zoom and rank (main, branch, other running track)
const RAIL_TILES_WIDTH_PX = ['interpolate', ['exponential', 1.4], ['zoom'],
    4, ['match', ['get', 'rank'], 'main', 0.7, 0.4],
    8, ['match', ['get', 'rank'], 'main', 1.6, 'branch', 1.1, 0.7],
    12, ['match', ['get', 'rank'], 'main', 3, 'branch', 2.2, 1.4],
    16, 4];
const BOUNDARY_LAYERS = ['boundary_state', 'boundary_country_z0-4', 'boundary_country_z5-'];
const LABEL_LAYERS = ['place_city', 'place_city_large', 'place_country_other', 'place_country_minor',
    'place_country_major'];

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
 * OpenFreeMap's style as the page shows it: Latin labels only, our letters, without what competes with the dots.
 * Without its sprite: the cities ask for an icon the sprite does not have (circle-11, it has circle_11), and nothing
 * else left uses it.
 */
export function boardStyle({ sprite, ...style }) {
    const layers = withLatinLabels(style).layers.filter(layer => !CLUTTER_LAYERS.test(layer.id)).map(withoutIcon);
    return { ...style, glyphs: MAP_GLYPHS_URL, layers };
}

function withoutIcon(layer) {
    if (!layer.layout?.['icon-image']) return layer;
    const { 'icon-image': icon, ...layout } = layer.layout;
    return { ...layer, layout };
}

/**
 * Under the base style's labels, rail as solid lines, and over it the lines without timetable dashed: the tiles join
 * OSM's short ways per tile.
 */
export function addRailTiles(map, tileJson) {
    for (const id of OSM_RAIL_LAYERS) {
        if (map.getLayer(id)) map.setLayoutProperty(id, 'visibility', 'none');
    }
    map.addSource(RAIL_TILES_LAYER, railTileSource(tileJson, location.origin));
    const firstLabel = map.getStyle().layers.find(layer => layer.type === 'symbol');
    const isMinor = ['==', ['get', 'rank'], RAIL_TILES_MINOR_RANK];
    map.addLayer({ id: RAIL_TILES_MINOR_LAYER, type: 'line', source: RAIL_TILES_LAYER,
        'source-layer': RAIL_TILES_SOURCE_LAYER, filter: isMinor,
        paint: { 'line-width': RAIL_TILES_MINOR_WIDTH_PX, 'line-dasharray': RAIL_TILES_MINOR_DASH,
            'line-opacity': RAIL_TILES_MINOR_OPACITY } }, firstLabel?.id);
    map.addLayer({ id: RAIL_TILES_LAYER, type: 'line', source: RAIL_TILES_LAYER,
        'source-layer': RAIL_TILES_SOURCE_LAYER, filter: ['!', isMinor],
        layout: { 'line-cap': 'round', 'line-join': 'round' },
        paint: { 'line-width': RAIL_TILES_WIDTH_PX } }, firstLabel?.id);
    map.addLayer({ id: UNTIMED_LAYER, type: 'line', source: RAIL_TILES_LAYER, 'source-layer': UNTIMED_SOURCE_LAYER,
        paint: { 'line-width': UNTIMED_WIDTH_PX, 'line-dasharray': UNTIMED_DASH } }, firstLabel?.id);
}

/** Recolours the base style down to land, water and rail, so the coloured dots carry the map. */
export function applyBoardColors(map) {
    const land = cssVar('--map-land');
    const water = cssVar('--map-water');
    setPaint(map, ['background'], 'background-color', land);
    setPaint(map, ['water'], 'fill-color', water);
    setPaint(map, ['waterway'], 'line-color', water);
    setPaint(map, LAND_FILL_LAYERS, 'fill-color', land);
    setPaint(map, RAIL_LAYERS, 'line-color', cssVar('--map-rail'));
    setPaint(map, [UNTIMED_LAYER], 'line-color', cssVar('--map-untimed'));
    setPaint(map, BOUNDARY_LAYERS, 'line-color', cssVar('--map-boundary'));
    setPaint(map, LABEL_LAYERS, 'text-color', cssVar('--map-label'));
    setPaint(map, LABEL_LAYERS, 'text-halo-color', cssVar('--map-label-halo'));
}

/** Skips ids the style doesn't have, so a changed base style only loses its recolouring. */
export function setPaint(map, layerIds, property, value) {
    for (const id of layerIds) {
        if (map.getLayer(id)) map.setPaintProperty(id, property, value);
    }
}

// The dark style draws railways almost invisibly and only from z13. Rail is the point of this app.
export function emphasizeRailway(map) {
    if (!map.getLayer('railway')) return;
    map.setLayerZoomRange('railway', RAILWAY_MIN_ZOOM, 24);
    map.setPaintProperty('railway', 'line-width',
        ['interpolate', ['exponential', 1.3], ['zoom'], RAILWAY_MIN_ZOOM, 0.8, 10, 1.4, 12, 2, 16, 3.5, 20, 7]);
}
