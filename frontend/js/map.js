import { Map, Marker, Popup, LngLatBounds, NavigationControl, addProtocol }
    from '../vendor/v2/maplibre-gl/maplibre-gl.mjs';
import { MAP_STYLE_URL, MAP_CENTER, MAP_ZOOM } from './config.js';
import { cssVar, escapeHtml, hasCoordinates, MAX_TRANSFER_LEVEL, transferLevel } from './util.js';
import { t } from './i18n.js';
import { withLatinLabels } from './map-labels.js';
import { railTileSource } from './rail-tiles.js';
import { fitPadding } from './fit-rules.js';
import { stationName } from './station-names.js';

// The reachable stations have a source and a dot layer per transfer level: a round of the search reaches one level, so
// only that round's stations are copied to MapLibre's workers and laid out, not all found so far
const LEVELS = Array.from({ length: MAX_TRANSFER_LEVEL + 1 }, (_, level) => level);
const REACHABLE_LAYERS = LEVELS.map(level => `reachable-stations-${level}`);
const DEBUG_LAYER = 'debug-stations';

const FIT_MAX_ZOOM = 12;
const RAILWAY_MIN_ZOOM = 8;
const POPUP_MAX_WIDTH = '360px';
// Close enough to see the streets and tracks around a place shown from the admin panel
const PLACE_ZOOM = 13;
const JOURNEY_LINE_WIDTH_PX = 5;
const JOURNEY_CASING_WIDTH_PX = 9;
const JOURNEY_UNMATCHED_WIDTH_PX = 3;
// Dash and gap, in line widths
const JOURNEY_UNMATCHED_DASH = [2, 2];
// Every station's kernel this wide; above the density threshold the kernels of nearby stations join into one area
const AREA_RADIUS_PX = 30;
const AREA_DENSITY_THRESHOLD = 0.05;
const AREA_OPACITY = 0.45;
// Index = transfer level; direct destinations stand out
const DOT_RADIUS_BY_LEVEL_PX = [6, 5, 4.5, 4, 3.5, 3];
// With the areas shown, the dots shrink so the areas carry the map
const AREA_DOT_SCALE = 0.5;
const DOT_STROKE_WIDTH_PX = 1;
// A hovered dot grows by this factor, and its station's name shows above it (#251)
const HOVER_DOT_SCALE = 1.6;
const HOVER_LABEL_OFFSET_PX = 12;
const HOVER_LABEL_MAX_WIDTH = '240px';
// A tap is less precise than a mouse, so on touch screens a dot answers a tap this far from its centre (#251)
const TOUCH_HIT_RADIUS_PX = 16;
// Invisible circles over the dots that clicks and hovers are tested against: wider than the dots on touch screens
const REACHABLE_HIT_LAYERS = LEVELS.map(level => `reachable-stations-hit-${level}`);
const AREA_DOT_STROKE_WIDTH_PX = 0.5;
// A station reached only through estimated days (#259) is a ring in its level's colour around the land's colour, wide
// enough to read as one; a train with estimated days and a line without timetable (#297) are dashed lines
const ESTIMATED_RING_SCALE = 2.5;
const JOURNEY_DASH = [1.5, 1];
const IS_ESTIMATED_ONLY = ['==', ['get', 'estimatedOnly'], true];
// Roads, buildings, towns and water names compete with the coloured dots; land, water, borders, country names and
// cities stay for orientation
const CLUTTER_LAYERS = new RegExp('^(road|highway|aeroway|building|railway_.*dashline|water_name|landuse_residential'
    + '|landcover_wood|landuse_park|place_(other|suburb|village|town|state))');
const LAND_FILL_LAYERS = ['landcover_ice_shelf', 'landcover_glacier'];
const OSM_RAIL_LAYERS = ['railway', 'railway_minor', 'railway_transit'];
// Our own rail-only tiles (#93), drawn in place of the OpenFreeMap layers, which start only at z8
const RAIL_TILES_LAYER = 'rail-tiles';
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
const UNTIMED_LAYER = 'rail-tiles-untimed';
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
// Station names from our own data (#96), by importance (stations reached without a stop between): the hubs from the
// Europe view, more as the map zooms in; within a zoom the more important name wins a collision
const STATION_LABEL_TIERS = [
    { minImportance: 12, minZoom: 4, sizePx: 13 },
    { minImportance: 8, minZoom: 6, sizePx: 12 },
    { minImportance: 4, minZoom: 8, sizePx: 11 },
    { minImportance: 0, minZoom: 10, sizePx: 11 }
];
const STATION_LABEL_MIN_ZOOM = Math.min(...STATION_LABEL_TIERS.map(({ minZoom }) => minZoom));
const STATION_LABEL_LAYERS = STATION_LABEL_TIERS.map((tier, index) => stationLabelLayerId(index));
const STATION_LABEL_FONT = ['Noto Sans Regular'];
const STATION_LABEL_OFFSET_EM = 0.6;
const STATION_LABEL_HALO_PX = 1.4;
const LANDSCAPE_MAX_ZOOM = 11;
const LANDSCAPE_MAX_PITCH_DEG = 80;
const LANDSCAPE_VIEW = { pitch: 55, bearing: -12 };
const EMPTY_COLLECTION = { type: 'FeatureCollection', features: [] };

let map;
const reachableFeatures = LEVELS.map(() => []);
// By stop id, for the hover: in the features, MapLibre would copy each name to its worker
const reachableNames = {};
// The levels whose source doesn't show their features yet; they go to the map in its next frame
const levelsToRender = new Set();
let shownStopIds = null;
let startMarker = null;
let placePopup = null;
let hoveredStopId = null;
let markedStopId = null;
let hoverLabel = null;

export { hasCoordinates };

/** Adds a button under the zoom buttons, styled like them. */
export function addMapButton(button) {
    const group = document.createElement('div');
    group.className = 'maplibregl-ctrl maplibregl-ctrl-group';
    group.append(button);
    map.addControl({ onAdd: () => group, onRemove: () => group.remove() }, 'top-right');
}

/** railTiles: a promise of the rail tiles' TileJSON, or of null to keep OpenFreeMap's rail layers. */
export function initMap(containerId, railTiles) {
    // The licences require the credit; spelled out, its own (i) toggle can't be mistaken for the about button
    map = new Map({
        container: containerId, center: MAP_CENTER, zoom: MAP_ZOOM,
        // The legal page must be one click from every view, and the attribution is always shown
        attributionControl: {
            compact: false,
            customAttribution: `<a href="${escapeHtml(t('about.legalPage'))}">${escapeHtml(t('map.legal'))}</a>`
        },
        locale: { 'NavigationControl.ZoomIn': t('map.zoomIn'), 'NavigationControl.ZoomOut': t('map.zoomOut') },
    });
    // Rewritten before the first render, which already fetches the fonts its labels need
    map.setStyle(MAP_STYLE_URL, { transformStyle: (previous, next) => withoutClutter(withLatinLabels(next)) });
    map.addControl(new NavigationControl({ showCompass: false }), 'top-right');
    return new Promise(resolve => map.on('load', async () => {
        const tileJson = await railTiles;
        if (tileJson) addRailTiles(tileJson);
        else emphasizeRailway();
        applyBoardColors();
        addDataLayers();
        resolve();
    }));
}

function withoutClutter(style) {
    return { ...style, layers: style.layers.filter(layer => !CLUTTER_LAYERS.test(layer.id)) };
}

/**
 * Under the base style's labels, rail as solid lines, and over it the lines without timetable dashed: the tiles join
 * OSM's short ways per tile.
 */
function addRailTiles(tileJson) {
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
function applyBoardColors() {
    const land = cssVar('--map-land');
    const water = cssVar('--map-water');
    setPaint(['background'], 'background-color', land);
    setPaint(['water'], 'fill-color', water);
    setPaint(['waterway'], 'line-color', water);
    setPaint(LAND_FILL_LAYERS, 'fill-color', land);
    setPaint(RAIL_LAYERS, 'line-color', cssVar('--map-rail'));
    setPaint([UNTIMED_LAYER], 'line-color', cssVar('--map-untimed'));
    setPaint(BOUNDARY_LAYERS, 'line-color', cssVar('--map-boundary'));
    setPaint(LABEL_LAYERS, 'text-color', cssVar('--map-label'));
    setPaint(LABEL_LAYERS, 'text-halo-color', cssVar('--map-label-halo'));
}

/** Skips ids the style doesn't have, so a changed base style only loses its recolouring. */
function setPaint(layerIds, property, value) {
    for (const id of layerIds) {
        if (map.getLayer(id)) map.setPaintProperty(id, property, value);
    }
}

// The dark style draws railways almost invisibly and only from z13. Rail is the point of this app.
function emphasizeRailway() {
    if (!map.getLayer('railway')) return;
    map.setLayerZoomRange('railway', RAILWAY_MIN_ZOOM, 24);
    map.setPaintProperty('railway', 'line-width',
        ['interpolate', ['exponential', 1.3], ['zoom'], RAILWAY_MIN_ZOOM, 0.8, 10, 1.4, 12, 2, 16, 3.5, 20, 7]);
}

/** ['match', level, 0, color0, 1, color1, …, colorOfMaxLevel] */
function colorByLevelExpression() {
    const pairs = [];
    for (let level = 0; level < MAX_TRANSFER_LEVEL; level++) pairs.push(level, cssVar(`--transfer-${level}`));
    return ['match', ['get', 'level'], ...pairs, cssVar(`--transfer-${MAX_TRANSFER_LEVEL}`)];
}

function addDataLayers() {
    // Ids by stop id, so a hovered station's feature state survives the source's redraws
    for (const level of LEVELS) {
        map.addSource(reachableSourceId(level), { type: 'geojson', data: EMPTY_COLLECTION, promoteId: 'stopId' });
    }
    addAreaLayers();

    map.addSource('debug', { type: 'geojson', data: EMPTY_COLLECTION });
    map.addLayer({ id: DEBUG_LAYER, type: 'circle', source: 'debug',
        paint: { 'circle-color': ['get', 'color'], 'circle-radius': ['get', 'radius'], 'circle-opacity': 0.75 } });

    // Below the stations, so the stops of the journey stay clickable on top of its lines
    map.addSource('journey', { type: 'geojson', data: EMPTY_COLLECTION });
    // A stop pair the tracks don't join (#110) is dashed and has no casing, so it doesn't pass for track
    const onTrack = ['!', ['get', 'unmatched']];
    map.addLayer({ id: 'journey-casing', type: 'line', source: 'journey', filter: onTrack,
        layout: { 'line-join': 'round', 'line-cap': 'round' },
        paint: { 'line-width': JOURNEY_CASING_WIDTH_PX } });
    map.addLayer({ id: 'journey-lines', type: 'line', source: 'journey',
        filter: ['all', onTrack, ['!', ['get', 'dashed']]],
        layout: { 'line-join': 'round', 'line-cap': 'round' },
        paint: { 'line-width': JOURNEY_LINE_WIDTH_PX } });
    map.addLayer({ id: 'journey-dashed', type: 'line', source: 'journey',
        filter: ['all', onTrack, ['get', 'dashed']],
        layout: { 'line-join': 'round' },
        paint: { 'line-width': JOURNEY_LINE_WIDTH_PX, 'line-dasharray': JOURNEY_DASH } });
    map.addLayer({ id: 'journey-unmatched', type: 'line', source: 'journey', filter: ['get', 'unmatched'],
        layout: { 'line-join': 'round' },
        paint: { 'line-width': JOURNEY_UNMATCHED_WIDTH_PX, 'line-dasharray': JOURNEY_UNMATCHED_DASH } });

    // Under the dots and beside them, so a name never hides a dot. The hubs' tier last: the layer on top is placed
    // first, so its names win collisions with the tiers below
    map.addSource('station-labels', { type: 'geojson', data: EMPTY_COLLECTION });
    for (let index = STATION_LABEL_TIERS.length - 1; index >= 0; index--) addStationLabelTier(index);

    // Direct connections (level 0) are drawn on top
    for (const level of LEVELS.toReversed()) {
        map.addLayer({ id: REACHABLE_LAYERS[level], type: 'circle', source: reachableSourceId(level),
            paint: {
                'circle-radius': dotRadiusExpression(level, 1),
                'circle-stroke-width': dotStrokeWidthExpression(DOT_STROKE_WIDTH_PX)
            } });
    }
    for (const level of LEVELS) {
        map.addLayer({ id: REACHABLE_HIT_LAYERS[level], type: 'circle', source: reachableSourceId(level),
            paint: {
                'circle-radius': isTouchScreen() ? TOUCH_HIT_RADIUS_PX : DOT_RADIUS_BY_LEVEL_PX[level],
                'circle-opacity': 0
            } });
    }
    applyDataColors();
    bindPointer();
}

function isTouchScreen() {
    return matchMedia('(pointer: coarse)').matches;
}

function reachableSourceId(level) {
    return `reachable-${level}`;
}

/** The radius of a level's dot, larger while the mouse is over it or its station is marked. */
function dotRadiusExpression(level, scale) {
    const hoverScale = ['case', ['any', ['boolean', ['feature-state', 'hover'], false],
        ['boolean', ['feature-state', 'marked'], false]], HOVER_DOT_SCALE, 1];
    return ['*', hoverScale, DOT_RADIUS_BY_LEVEL_PX[level] * scale];
}

// One hit test per mouse move for cursor and hover: each delegated listener of MapLibre would test the dots again
function bindPointer() {
    // A tap opens the station at once, and the mouse events a tap fakes would leave its name standing
    const hovers = !isTouchScreen();
    function point(hits, at) {
        map.getCanvas().style.cursor = hits.length > 0 ? 'pointer' : '';
        const stations = hovers ? hits.filter(hit => hit.layer.id !== DEBUG_LAYER) : [];
        setHoveredStation(stations.length > 0 ? nearestFeature(stations, at) : null);
    }
    map.on('mousemove', e => point(pointsAt(e.point), e.point));
    map.on('mouseout', () => point([]));
}

/** The dots and debug dots at the screen position. */
function pointsAt(position) {
    return map.queryRenderedFeatures(position, { layers: [...REACHABLE_HIT_LAYERS, DEBUG_LAYER] });
}

/** Enlarges the feature's dot and names its station above it; null ends the hover. */
function setHoveredStation(feature) {
    const stopId = feature?.properties.stopId ?? null;
    if (stopId === hoveredStopId) return;
    if (hoveredStopId !== null) setStationState(hoveredStopId, { hover: false });
    hoverLabel?.remove();
    hoverLabel = null;
    hoveredStopId = stopId;
    if (stopId === null) return;
    setStationState(stopId, { hover: true });
    hoverLabel = addHoverLabel(map, feature.geometry.coordinates, reachableNames[stopId]);
}

/** Sets the state in every level's source, as only the source knows which stations it has. */
function setStationState(stopId, state) {
    for (const level of LEVELS) map.setFeatureState({ source: reachableSourceId(level), id: stopId }, state);
}

function addHoverLabel(targetMap, lngLat, text, maxWidth = HOVER_LABEL_MAX_WIDTH) {
    const label = new Popup({ closeButton: false, closeOnClick: false, offset: HOVER_LABEL_OFFSET_PX, maxWidth,
        className: 'station-popup station-hover' })
        .setLngLat(lngLat)
        .setText(text)
        .addTo(targetMap);
    snapToWholePixels(label.getElement());
    return label;
}

/** Of the features under the mouse or finger, the one whose centre is closest to it. */
function nearestFeature(features, position) {
    const squaredDistance = feature => map.project(feature.geometry.coordinates).distSqr(position);
    return features.reduce((nearest, feature) =>
        squaredDistance(feature) < squaredDistance(nearest) ? feature : nearest);
}

/** Re-reads every map colour from the CSS variables; call after the theme changed. */
export function applyThemeColors() {
    applyBoardColors();
    applyDataColors();
}

function applyDataColors() {
    const colorByLevel = colorByLevelExpression();
    const stroke = cssVar('--marker-stroke');
    setPaint(['journey-casing'], 'line-color', stroke);
    setPaint(['journey-lines', 'journey-dashed', 'journey-unmatched'], 'line-color', colorByLevel);
    setPaint(STATION_LABEL_LAYERS, 'text-color', cssVar('--map-label'));
    setPaint(STATION_LABEL_LAYERS, 'text-halo-color', cssVar('--map-label-halo'));
    for (const level of LEVELS) {
        const color = cssVar(`--transfer-${level}`);
        setPaint([REACHABLE_LAYERS[level]], 'circle-color',
            ['case', IS_ESTIMATED_ONLY, cssVar('--map-land'), color]);
        setPaint([REACHABLE_LAYERS[level]], 'circle-stroke-color', ['case', IS_ESTIMATED_ONLY, color, stroke]);
        setPaint([areaLayerId(level)], 'heatmap-color',
            ['step', ['heatmap-density'], 'transparent', AREA_DENSITY_THRESHOLD, color]);
    }
}

function stationLabelLayerId(index) {
    return `station-labels-${index}`;
}

/** Each tier's names from its zoom on; a tier holds only the stations no tier above it named. */
function addStationLabelTier(index) {
    const { minImportance, minZoom, sizePx } = STATION_LABEL_TIERS[index];
    const upper = STATION_LABEL_TIERS[index - 1];
    const importance = ['get', 'importance'];
    const filter = ['all', ['>=', importance, minImportance]];
    if (upper) filter.push(['<', importance, upper.minImportance]);
    map.addLayer({ id: stationLabelLayerId(index), type: 'symbol', source: 'station-labels', minzoom: minZoom, filter,
        layout: {
            'text-field': ['get', 'name'], 'text-font': STATION_LABEL_FONT, 'text-size': sizePx,
            'text-anchor': 'left', 'text-offset': [STATION_LABEL_OFFSET_EM, 0],
            'symbol-sort-key': ['-', importance]
        },
        paint: { 'text-halo-width': STATION_LABEL_HALO_PX } });
}

/**
 * Calls back with the view's bounds ([[west, south], [east, north]]) now and after each move, as long as the view is
 * zoomed in far enough to name stations.
 */
export function onStationLabelView(callback) {
    function report() {
        if (map.getZoom() >= STATION_LABEL_MIN_ZOOM) callback(map.getBounds().toArray());
    }
    map.on('moveend', report);
    report();
}

/**
 * Calls back with whether any line without timetable (#247) is drawn in the view: once the map has drawn it, and
 * again whenever that changes after a move, zoom or tile load.
 */
export function onUntimedLinesShown(callback) {
    let shown = null;
    // Only the view and its tiles decide, so an idle map after a hover or a search round is not queried again
    let stale = true;
    map.on('moveend', () => { stale = true; });
    map.on('sourcedata', e => {
        if (e.sourceId === RAIL_TILES_LAYER && e.tile) stale = true;
    });
    map.on('idle', () => {
        if (!stale) return;
        stale = false;
        const now = Boolean(map.getLayer(UNTIMED_LAYER))
            && map.queryRenderedFeatures({ layers: [UNTIMED_LAYER] }).length > 0;
        if (now === shown) return;
        shown = now;
        callback(now);
    });
}

/** Names the stations ({ id, name, latitude, longitude, importance }) on the map, in the interface language. */
export function setStationLabels(labels) {
    const features = labels.map(label => pointFeature(label.longitude, label.latitude,
        { name: stationName(label.id, label.name), importance: label.importance }));
    map.getSource('station-labels').setData({ type: 'FeatureCollection', features });
}

/**
 * One heatmap per transfer level, cut off at a density step so it reads as a solid area. The GPU redraws it on every
 * frame, so zooming costs nothing. Direct connections (level 0) are drawn on top.
 */
function addAreaLayers() {
    for (const level of LEVELS.toReversed()) {
        map.addLayer({ id: areaLayerId(level), type: 'heatmap', source: reachableSourceId(level),
            layout: { visibility: 'none' },
            paint: {
                'heatmap-radius': AREA_RADIUS_PX,
                'heatmap-opacity': AREA_OPACITY,
            } });
    }
}

function areaLayerId(level) {
    return `reach-area-${level}`;
}

/** Shows or hides the reach areas drawn around the reachable stations, with smaller dots while they are shown. */
export function setAreasVisible(visible) {
    const strokeWidth = dotStrokeWidthExpression(visible ? AREA_DOT_STROKE_WIDTH_PX : DOT_STROKE_WIDTH_PX);
    for (const level of LEVELS) {
        map.setLayoutProperty(areaLayerId(level), 'visibility', visible ? 'visible' : 'none');
        map.setPaintProperty(REACHABLE_LAYERS[level], 'circle-radius',
            dotRadiusExpression(level, visible ? AREA_DOT_SCALE : 1));
        map.setPaintProperty(REACHABLE_LAYERS[level], 'circle-stroke-width', strokeWidth);
    }
}

function dotStrokeWidthExpression(widthPx) {
    return ['case', IS_ESTIMATED_ONLY, widthPx * ESTIMATED_RING_SCALE, widthPx];
}

function pointFeature(lon, lat, properties) {
    return { type: 'Feature', geometry: { type: 'Point', coordinates: [lon, lat] }, properties };
}

/** Adds streamed stations; a level is redrawn at most once per frame however many batches arrive. */
export function addReachableStations(stations) {
    for (const s of stations) {
        if (!hasCoordinates(s.latitude, s.longitude)) continue;
        const level = transferLevel(s.transfers);
        const estimatedOnly = s.estimatedOnly === true;
        reachableNames[s.stopId] = stationName(s.stopId, s.stopName);
        reachableFeatures[level].push(pointFeature(s.longitude, s.latitude,
            estimatedOnly ? { stopId: s.stopId, estimatedOnly } : { stopId: s.stopId }));
        scheduleReachableRender(level);
    }
}

/**
 * Marks the station a search starts from (latitude, longitude); one without coordinates only removes the old marker.
 * An HTML marker, so it stays above every dot and line drawn on the canvas.
 */
export function setStartStation(station) {
    startMarker?.remove();
    startMarker = null;
    if (!hasCoordinates(station.latitude, station.longitude)) return;
    const element = document.createElement('div');
    element.className = 'start-marker';
    startMarker = new Marker({ element, anchor: 'center' })
        .setLngLat([station.longitude, station.latitude])
        .addTo(map);
}

export function clearReachableStations() {
    clearJourney();
    setHoveredStation(null);
    for (const level of LEVELS) {
        if (reachableFeatures[level].length === 0) continue;
        reachableFeatures[level] = [];
        scheduleReachableRender(level);
    }
}

function scheduleReachableRender(level) {
    if (levelsToRender.size === 0) requestAnimationFrame(renderReachable);
    levelsToRender.add(level);
}

function renderReachable() {
    for (const level of levelsToRender) {
        map.getSource(reachableSourceId(level))
            .setData({ type: 'FeatureCollection', features: reachableFeatures[level] });
    }
    levelsToRender.clear();
}

/**
 * Draws the lines ([lon, lat] coordinates, a level for the colour, unmatched for a stop pair off the tracks, dashed
 * for a train whose days are estimated or a line without timetable) and hides every station not in stopIds.
 */
export function showJourney({ stopIds, lines }) {
    const features = lines.map(line => ({ type: 'Feature',
        geometry: { type: 'LineString', coordinates: line.coordinates },
        properties: { level: line.level, unmatched: line.unmatched, dashed: line.dashed } }));
    map.getSource('journey').setData({ type: 'FeatureCollection', features });
    showOnlyStations(stopIds);
}

export function clearJourney() {
    map.getSource('journey').setData(EMPTY_COLLECTION);
    showOnlyStations(null);
    markStation(null);
}

/** Enlarges the station's dot like a hovered one, so the journey's destination stands out; null ends it. */
export function markStation(stopId) {
    if (markedStopId !== null) setStationState(markedStopId, { marked: false });
    markedStopId = stopId;
    if (stopId !== null) setStationState(stopId, { marked: true });
}

/** Null shows all again. The hit circles of hidden stations go too, so they can't be clicked or hovered. */
function showOnlyStations(stopIds) {
    // MapLibre lays out every station again on a new filter, even null for none: every search would wait for that
    if (stopIds === null && shownStopIds === null) return;
    shownStopIds = stopIds;
    const filter = stopIds && ['in', ['get', 'stopId'], ['literal', stopIds]];
    [...REACHABLE_LAYERS, ...REACHABLE_HIT_LAYERS].forEach(layerId => map.setFilter(layerId, filter));
}

/** Each station needs lat, lon, color, radius; all its fields become feature properties for the popup. */
export function setDebugStations(stations) {
    const features = stations.map(s => pointFeature(s.lon, s.lat, s));
    map.getSource('debug').setData({ type: 'FeatureCollection', features });
}

/** Points are [lon, lat] pairs; cover ({ right } or { bottom }, in px) is the part of the map a panel lies over. */
export function fitToPoints(points, cover = {}) {
    if (points.length === 0) return;
    const bounds = points.reduce((b, p) => b.extend(p), new LngLatBounds(points[0], points[0]));
    map.fitBounds(bounds, { padding: fitPadding(mapSize(), cover), maxZoom: FIT_MAX_ZOOM });
}

/** Moves straight to the bounds ([[west, south], [east, north]]), without the fly animation. */
export function jumpToBounds(bounds) {
    map.fitBounds(bounds, { padding: fitPadding(mapSize()), maxZoom: FIT_MAX_ZOOM, animate: false });
}

function mapSize() {
    const { clientWidth, clientHeight } = map.getContainer();
    return { width: clientWidth, height: clientHeight };
}

/** Flies to the position and shows html in a popup there, in place of the last one shown this way. */
export function showPlace(lat, lon, html) {
    placePopup?.remove();
    map.flyTo({ center: [lon, lat], zoom: PLACE_ZOOM });
    placePopup = openPopup([lon, lat], html);
}

function openPopup(lngLat, html) {
    const popup = new Popup({ maxWidth: POPUP_MAX_WIDTH, className: 'station-popup' })
        .setLngLat(lngLat)
        .setHTML(html)
        .addTo(map);
    snapToWholePixels(popup.getElement());
    return popup;
}

/** Calls callback(featureProperties) when a station's dot is clicked. */
export function onStationClick(callback) {
    map.on('click', REACHABLE_HIT_LAYERS, e => callback(nearestFeature(e.features, e.point).properties));
}

/** Shows a popup with buildHtml(featureProperties) when a debug dot is clicked. */
export function onDebugStationPopup(buildHtml) {
    map.on('click', DEBUG_LAYER, e => {
        const feature = nearestFeature(e.features, e.point);
        openPopup(feature.geometry.coordinates, buildHtml(feature.properties));
    });
}

/** Calls callback when the map is clicked anywhere but on a point. */
export function onEmptyMapClick(callback) {
    map.on('click', e => {
        if (pointsAt(e.point).length === 0) callback();
    });
}

/**
 * A second map with the admin landscape (#349) in `container`, in a style of landscapeStyle, first showing `home`
 * ([[west, south], [east, north]]). terrain: the style's height source and its URLs' protocol, loadTile(url), which
 * resolves to a tile's elevation as an ImageBitmap, and exaggerationAt(zoom), read again by updateHeight().
 * labelAt(place, kmPerPx) gives the label ({ longitude, latitude, text }) of the station at the mouse, or null.
 * The landscape's modules are passed in, not imported: only administrators load them.
 */
export function createLandscapeMap(container, { style, home, terrain, labelAt }) {
    addProtocol(terrain.protocol, async ({ url }) => ({ data: await terrain.loadTile(url) }));
    const landscape = new Map({ container, style, bounds: home, fitBoundsOptions: LANDSCAPE_VIEW,
        maxZoom: LANDSCAPE_MAX_ZOOM, maxPitch: LANDSCAPE_MAX_PITCH_DEG, attributionControl: { compact: false } });
    landscape.addControl(new NavigationControl({ visualizePitch: true }), 'top-right');
    let exaggeration = null;
    function applyHeight() {
        const next = terrain.exaggerationAt(landscape.getZoom());
        if (next === exaggeration) return;
        exaggeration = next;
        landscape.setTerrain(next > 0 ? { source: terrain.source, exaggeration: next } : null);
    }
    landscape.once('style.load', () => {
        applyHeight();
        landscape.on('zoomend', applyHeight);
    });
    bindLandscapeHover(landscape, labelAt);
    return {
        updateHeight() {
            if (exaggeration !== null) applyHeight();
        },
        showHome() {
            landscape.fitBounds(home, LANDSCAPE_VIEW);
        },
        remove() {
            landscape.remove();
        },
    };
}

function bindLandscapeHover(landscape, labelAt) {
    let shownLabel = null;
    let popup = null;
    function show(label) {
        if (label?.text === shownLabel?.text) return;
        popup?.remove();
        popup = label && addHoverLabel(landscape, [label.longitude, label.latitude], label.text, POPUP_MAX_WIDTH);
        shownLabel = label;
    }
    landscape.on('mousemove', ({ lngLat, point }) => {
        // The ground a pixel further, as a map unit is longer on screen near the viewer than at the horizon
        const beside = landscape.unproject([point.x + 1, point.y]);
        show(labelAt({ longitude: lngLat.lng, latitude: lngLat.lat }, lngLat.distanceTo(beside) / 1000));
    });
    landscape.on('mouseout', () => show(null));
}

/**
 * MapLibre places a popup with translate(-50%, -100%), so a fractional or odd size puts it between pixels and its
 * text renders soft. Growing the content to an even whole-pixel size keeps every anchor on the pixel grid.
 */
function snapToWholePixels(popupElement) {
    const content = popupElement.querySelector('.maplibregl-popup-content');
    const outer = popupElement.getBoundingClientRect();
    const inner = content.getBoundingClientRect();
    content.style.width = `${inner.width + roundUpToEven(outer.width) - outer.width}px`;
    content.style.height = `${inner.height + roundUpToEven(outer.height) - outer.height}px`;
}

function roundUpToEven(px) {
    return Math.ceil(px / 2) * 2;
}
