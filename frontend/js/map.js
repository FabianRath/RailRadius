import { Map, Marker, LngLatBounds, NavigationControl } from '../vendor/v2/maplibre-gl/maplibre-gl.mjs';
import { MAP_STYLE_URL, MAP_CENTER, MAP_ZOOM } from './config.js';
import { cssVar, escapeHtml, hasCoordinates, MAX_TRANSFER_LEVEL, transferLevel } from './util.js';
import { t } from './i18n.js';
import {
    addRailTiles, applyBoardColors, boardStyle, emphasizeRailway, RAIL_TILES_LAYER, setPaint, UNTIMED_LAYER
} from './map-base.js';
import { addHoverLabel, openPopup } from './map-popups.js';
import { fitPadding } from './fit-rules.js';
import { stationName } from './station-names.js';

// The reachable stations have a source and a dot layer per transfer level: a round of the search reaches one level, so
// only that round's stations are copied to MapLibre's workers and laid out, not all found so far
const LEVELS = Array.from({ length: MAX_TRANSFER_LEVEL + 1 }, (_, level) => level);
// A shown journey's stops are drawn from a second, small set of the same sources and layers while the set of all
// stations is see-through: a filter would have MapLibre lay out every station again, on opening and on closing
const REACHABLE = 'reachable';
const JOURNEY_STOPS = 'journey-stops';
const STATION_SETS = [REACHABLE, JOURNEY_STOPS];
const DEBUG_LAYER = 'debug-stations';

const FIT_MAX_ZOOM = 12;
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
// A tap is less precise than a mouse, so on touch screens a dot answers a tap this far from its centre (#251)
const TOUCH_HIT_RADIUS_PX = 16;
const AREA_DOT_STROKE_WIDTH_PX = 0.5;
// A station reached only through estimated days (#259) is a ring in its level's colour around the land's colour, wide
// enough to read as one; a train with estimated days and a line without timetable (#297) are dashed lines
const ESTIMATED_RING_SCALE = 2.5;
const JOURNEY_DASH = [1.5, 1];
const IS_ESTIMATED_ONLY = ['==', ['get', 'estimatedOnly'], true];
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
const EMPTY_COLLECTION = { type: 'FeatureCollection', features: [] };

let map;
const reachableFeatures = LEVELS.map(() => []);
// The levels whose source doesn't show their features yet; they go to the map in its next frame
const levelsToRender = new Set();
// The stops of the shown journey as a Set, or null without one
let shownStopIds = null;
// The levels whose reachable dots are see-through, and those to change (hidden while a journey is shown) once the source
// that takes over has loaded: no frame is without the journey's stops, or shows the dots of the search before again
const seeThroughLevels = new Set();
const pendingLevels = new Set();
let startMarker = null;
let placePopup = null;
let hoveredStopId = null;
let markedStopId = null;
let hoverLabel = null;
// Asked for the hovered dot's name only: in the features, MapLibre would copy every name to its worker
let nameOfStation;

/** Adds a button under the zoom buttons, styled like them. */
export function addMapButton(button) {
    const group = document.createElement('div');
    group.className = 'maplibregl-ctrl maplibregl-ctrl-group';
    group.append(button);
    map.addControl({ onAdd: () => group, onRemove: () => group.remove() }, 'top-right');
}

/**
 * railTiles: a promise of the rail tiles' TileJSON, or of null to keep OpenFreeMap's rail layers. stationLabel(stopId)
 * gives the name to show for a reachable station's dot.
 */
export function initMap(containerId, railTiles, stationLabel) {
    nameOfStation = stationLabel;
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
    map.setStyle(MAP_STYLE_URL, { transformStyle: (previous, next) => boardStyle(next) });
    map.addControl(new NavigationControl({ showCompass: false }), 'top-right');
    return new Promise(resolve => map.on('load', async () => {
        const tileJson = await railTiles;
        if (tileJson) addRailTiles(map, tileJson);
        else emphasizeRailway(map);
        applyBoardColors(map);
        addDataLayers();
        resolve();
    }));
}

/** ['match', level, 0, color0, 1, color1, …, colorOfMaxLevel] */
function colorByLevelExpression() {
    const pairs = [];
    for (let level = 0; level < MAX_TRANSFER_LEVEL; level++) pairs.push(level, cssVar(`--transfer-${level}`));
    return ['match', ['get', 'level'], ...pairs, cssVar(`--transfer-${MAX_TRANSFER_LEVEL}`)];
}

function addDataLayers() {
    // Ids by stop id, so a hovered station's feature state survives the source's redraws
    for (const set of STATION_SETS) {
        for (const level of LEVELS) {
            map.addSource(sourceId(set, level), { type: 'geojson', data: EMPTY_COLLECTION, promoteId: 'stopId' });
        }
    }
    addAreaLayers();

    map.addSource('debug', { type: 'geojson', data: EMPTY_COLLECTION });
    map.addLayer({ id: DEBUG_LAYER, type: 'circle', source: 'debug',
        paint: { 'circle-color': ['get', 'color'], 'circle-radius': ['get', 'radius'], 'circle-opacity': 0.75 } });

    addJourneyLayers();

    // Under the dots and beside them, so a name never hides a dot. The hubs' tier last: the layer on top is placed
    // first, so its names win collisions with the tiers below
    map.addSource('station-labels', { type: 'geojson', data: EMPTY_COLLECTION });
    for (let index = STATION_LABEL_TIERS.length - 1; index >= 0; index--) addStationLabelTier(index);

    addDotLayers();
    // A source counts as loaded when it reports its new metadata, though its tiles are only reloaded after that
    map.on('sourcedata', e => {
        if (e.sourceDataType !== 'metadata') switchLoadedDots();
    });
    applyDataColors();
    bindPointer();
}

// Added before the dots, so the stops of the journey stay clickable on top of its lines
function addJourneyLayers() {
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
}

function addDotLayers() {
    // Direct connections (level 0) are drawn on top
    for (const set of STATION_SETS) {
        for (const level of LEVELS.toReversed()) {
            map.addLayer({ id: dotLayerId(set, level), type: 'circle', source: sourceId(set, level),
                paint: {
                    'circle-radius': dotRadiusExpression(level, 1),
                    'circle-stroke-width': dotStrokeWidthExpression(DOT_STROKE_WIDTH_PX),
                    // Hidden and shown at once, not faded, while a journey opens and closes
                    'circle-opacity-transition': { duration: 0 },
                    'circle-stroke-opacity-transition': { duration: 0 }
                } });
        }
    }
    for (const set of STATION_SETS) {
        for (const level of LEVELS) {
            map.addLayer({ id: hitLayerId(set, level), type: 'circle', source: sourceId(set, level),
                paint: {
                    'circle-radius': isTouchScreen() ? TOUCH_HIT_RADIUS_PX : DOT_RADIUS_BY_LEVEL_PX[level],
                    'circle-opacity': 0
                } });
        }
    }
}

function isTouchScreen() {
    return matchMedia('(pointer: coarse)').matches;
}

function sourceId(set, level) {
    return `${set}-${level}`;
}

function dotLayerId(set, level) {
    return `${set}-stations-${level}`;
}

/** Invisible circles over the dots that clicks and hovers are tested against: wider than the dots on touch screens. */
function hitLayerId(set, level) {
    return `${set}-stations-hit-${level}`;
}

/** The hit circles of the stations drawn: the others can't be clicked or hovered. */
function stationHitLayers() {
    return LEVELS.map(level => hitLayerId(seeThroughLevels.has(level) ? JOURNEY_STOPS : REACHABLE, level));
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
    return map.queryRenderedFeatures(position, { layers: [...stationHitLayers(), DEBUG_LAYER] });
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
    // None for a dot of the search before, still drawn while the new one starts
    const name = nameOfStation(stopId);
    if (name !== undefined) hoverLabel = addHoverLabel(map, feature.geometry.coordinates, name);
}

/** Sets the state in every station source, as only the source knows which stations it has. */
function setStationState(stopId, state) {
    for (const set of STATION_SETS) {
        for (const level of LEVELS) map.setFeatureState({ source: sourceId(set, level), id: stopId }, state);
    }
}

/** Of the features under the mouse or finger, the one whose centre is closest to it. */
function nearestFeature(features, position) {
    const squaredDistance = feature => map.project(feature.geometry.coordinates).distSqr(position);
    return features.reduce((nearest, feature) =>
        squaredDistance(feature) < squaredDistance(nearest) ? feature : nearest);
}

/** Re-reads every map colour from the CSS variables; call after the theme changed. */
export function applyThemeColors() {
    applyBoardColors(map);
    applyDataColors();
}

function applyDataColors() {
    const colorByLevel = colorByLevelExpression();
    const stroke = cssVar('--marker-stroke');
    setPaint(map, ['journey-casing'], 'line-color', stroke);
    setPaint(map, ['journey-lines', 'journey-dashed', 'journey-unmatched'], 'line-color', colorByLevel);
    setPaint(map, STATION_LABEL_LAYERS, 'text-color', cssVar('--map-label'));
    setPaint(map, STATION_LABEL_LAYERS, 'text-halo-color', cssVar('--map-label-halo'));
    for (const level of LEVELS) {
        const color = cssVar(`--transfer-${level}`);
        const dotLayers = STATION_SETS.map(set => dotLayerId(set, level));
        setPaint(map, dotLayers, 'circle-color', ['case', IS_ESTIMATED_ONLY, cssVar('--map-land'), color]);
        setPaint(map, dotLayers, 'circle-stroke-color', ['case', IS_ESTIMATED_ONLY, color, stroke]);
        setPaint(map, [areaLayerId(level)], 'heatmap-color',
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
        map.addLayer({ id: areaLayerId(level), type: 'heatmap', source: sourceId(REACHABLE, level),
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
        for (const set of STATION_SETS) {
            map.setPaintProperty(dotLayerId(set, level), 'circle-radius',
                dotRadiusExpression(level, visible ? AREA_DOT_SCALE : 1));
            map.setPaintProperty(dotLayerId(set, level), 'circle-stroke-width', strokeWidth);
        }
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
    for (const level of LEVELS) {
        if (reachableFeatures[level].length === 0) continue;
        reachableFeatures[level] = [];
        scheduleReachableRender(level);
    }
    // Hidden dots stay so until their source holds the new search's
    removeJourney();
    setHoveredStation(null);
}

function scheduleReachableRender(level) {
    if (levelsToRender.size === 0) requestAnimationFrame(renderReachable);
    levelsToRender.add(level);
}

function renderReachable() {
    for (const level of levelsToRender) {
        map.getSource(sourceId(REACHABLE, level))
            .setData({ type: 'FeatureCollection', features: reachableFeatures[level] });
    }
    levelsToRender.clear();
    // A stop of the shown journey may arrive with a later batch of the search
    if (shownStopIds !== null) renderJourneyStops();
}

function renderJourneyStops() {
    for (const level of LEVELS) {
        const features = shownStopIds === null ? []
            : reachableFeatures[level].filter(feature => shownStopIds.has(feature.properties.stopId));
        map.getSource(sourceId(JOURNEY_STOPS, level)).setData({ type: 'FeatureCollection', features });
    }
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
    removeJourney();
    // The dots are still the search's own: back at once
    pendingLevels.clear();
    for (const level of LEVELS) setSeeThrough(level, false);
}

function removeJourney() {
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

/** Draws only the stations in stopIds; null shows all again. */
function showOnlyStations(stopIds) {
    if (stopIds === null && shownStopIds === null) return;
    shownStopIds = stopIds && new Set(stopIds);
    renderJourneyStops();
    for (const level of LEVELS) pendingLevels.add(level);
}

function switchLoadedDots() {
    const seeThrough = shownStopIds !== null;
    for (const level of pendingLevels) {
        // A cleared level's source holds the old stations until the next frame has given it the new data
        if (!seeThrough && levelsToRender.has(level)) continue;
        if (!map.isSourceLoaded(sourceId(seeThrough ? JOURNEY_STOPS : REACHABLE, level))) continue;
        pendingLevels.delete(level);
        setSeeThrough(level, seeThrough);
    }
}

function setSeeThrough(level, seeThrough) {
    if (seeThroughLevels.has(level) === seeThrough) return;
    if (seeThrough) seeThroughLevels.add(level);
    else seeThroughLevels.delete(level);
    const opacity = seeThrough ? 0 : 1;
    map.setPaintProperty(dotLayerId(REACHABLE, level), 'circle-opacity', opacity);
    map.setPaintProperty(dotLayerId(REACHABLE, level), 'circle-stroke-opacity', opacity);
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
    placePopup = openPopup(map, [lon, lat], html);
}

/** Calls callback(featureProperties) when a station's dot is clicked. */
export function onStationClick(callback) {
    map.on('click', e => {
        const stations = map.queryRenderedFeatures(e.point, { layers: stationHitLayers() });
        if (stations.length > 0) callback(nearestFeature(stations, e.point).properties);
    });
}

/** Shows a popup with buildHtml(featureProperties) when a debug dot is clicked. */
export function onDebugStationPopup(buildHtml) {
    map.on('click', DEBUG_LAYER, e => {
        const feature = nearestFeature(e.features, e.point);
        openPopup(map, feature.geometry.coordinates, buildHtml(feature.properties));
    });
}

/** Calls callback when the map is clicked anywhere but on a point. */
export function onEmptyMapClick(callback) {
    map.on('click', e => {
        if (pointsAt(e.point).length === 0) callback();
    });
}
