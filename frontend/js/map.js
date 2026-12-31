import {
    loadMapLibrary, Map, mapIsReady, mapWillNotCome, Marker, NavigationControl, onMap
} from './map-loading.js';
import { MAP_STYLE_URL, MAP_CENTER, MAP_ZOOM } from './config.js';
import { cssVar, escapeHtml, hasCoordinates } from './util.js';
import { t } from './i18n.js';
import {
    addRailTiles, applyBoardColors, boardStyle, emphasizeRailway, pointFeature, pointSource, RAIL_TILES_LAYER,
    setPaint, UNTIMED_LAYER
} from './map-base.js';
import { openPopup } from './map-popups.js';
import { retryLettersOnMove } from './map-glyphs.js';
import { addStationLayers, applyStationColors } from './map-stations.js';
import { boundsOf, fitPadding } from './fit-rules.js';
import { stationName } from './station-names.js';

const FIT_MAX_ZOOM = 12;
// How long, once MapLibre is there, the map waits to be told what to show first: a map that starts there loads nothing
// of another place
const FIRST_VIEW_PATIENCE_MS = 2000;
// Close enough to see the streets and tracks around a place shown from the admin panel
const PLACE_ZOOM = 13;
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

let map;
let startMarkers = [];
let placePopup = null;
// The last bounds asked for ({ bounds, cover }), where the map starts if asked before it exists
let askedView = null;
// A search, a place or the visitor's own hand has chosen the view: the first view comes too late then
let viewChosen = false;
let endFirstViewWait;
const firstViewWait = new Promise(resolve => { endFirstViewWait = resolve; });
// From then on a move is flown; before, nobody sees the way, whose tiles would be loaded for nothing
let isShown = false;

/**
 * Loads MapLibre and draws the page's map; fails without WebGL or without the map's files and style. railTiles: a
 * promise of the rail tiles' TileJSON, or of null to keep OpenFreeMap's rail layers. stationLabel(stopId) gives the
 * name to show for a reachable station's dot.
 */
export async function initMap(containerId, railTiles, stationLabel) {
    try {
        await loadMapLibrary();
        await Promise.race([firstViewWait, new Promise(resolve => setTimeout(resolve, FIRST_VIEW_PATIENCE_MS))]);
        await drawBaseMap(containerId);
        const tileJson = await railTiles;
        if (tileJson) addRailTiles(map, tileJson);
        else emphasizeRailway(map);
        applyBoardColors(map);
        addStationLayers(map, stationLabel, addStationLabelLayers);
        applyDataColors();
    } catch (error) {
        map?.remove();
        map = undefined;
        mapWillNotCome();
        throw error;
    }
    isShown = true;
    mapIsReady();
}

async function drawBaseMap(containerId) {
    // The licences require the credit; spelled out, its own (i) toggle can't be mistaken for the about button
    map = new Map({
        container: containerId, ...startCamera(containerId),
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
    map.on('movestart', ({ originalEvent }) => {
        if (originalEvent) viewChosen = true;
    });
    await firstDrawing();
    retryLettersOnMove(map);
}

function startCamera(containerId) {
    if (!askedView) return { center: MAP_CENTER, zoom: MAP_ZOOM };
    const { bounds, cover } = askedView;
    return { bounds, fitBoundsOptions: fitOptions(document.getElementById(containerId), cover) };
}

/** Until the first view is drawn; fails if the style can't be fetched, as 'load' would never come then. */
function firstDrawing() {
    return new Promise((resolve, reject) => {
        const fail = ({ error }) => reject(error);
        map.once('error', fail);
        // From here on an error is one tile's or font's, which the map does without
        map.once('style.load', () => map.off('error', fail));
        map.once('load', resolve);
    });
}

/** Resolves once the map has drawn its view; never without a map. */
export function whenMapIdle() {
    return new Promise(resolve => onMap(() => {
        map.once('idle', resolve);
        // A map at rest already would fire nothing
        map.triggerRepaint();
    }));
}

/** Re-reads every map colour from the CSS variables; call after the theme changed. */
export function applyThemeColors() {
    onMap(() => {
        applyBoardColors(map);
        applyDataColors();
    });
}

function applyDataColors() {
    applyStationColors();
    setPaint(map, STATION_LABEL_LAYERS, 'text-color', cssVar('--map-label'));
    setPaint(map, STATION_LABEL_LAYERS, 'text-halo-color', cssVar('--map-label-halo'));
}

// Under the dots and beside them, so a name never hides a dot. The hubs' tier last: the layer on top is placed first,
// so its names win collisions with the tiers below
function addStationLabelLayers() {
    map.addSource('station-labels', pointSource());
    for (let index = STATION_LABEL_TIERS.length - 1; index >= 0; index--) addStationLabelTier(index);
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
 * Calls back with the view's bounds ([[west, south], [east, north]]) and zoom now and after each move, as long as the
 * view is zoomed in far enough to name stations.
 */
export function onStationLabelView(callback) {
    function report() {
        if (map.getZoom() >= STATION_LABEL_MIN_ZOOM) callback(map.getBounds().toArray(), map.getZoom());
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
 * Marks the stations a search starts from (latitude, longitude), in place of the last search's; one without coordinates
 * gets no marker. HTML markers, so they stay above every dot and line drawn on the canvas.
 */
export function setStartStations(stations) {
    onMap(() => {
        startMarkers.forEach(marker => marker.remove());
        startMarkers = stations.filter(station => hasCoordinates(station.latitude, station.longitude))
            .map(({ longitude, latitude }) => {
                const element = document.createElement('div');
                element.className = 'start-marker';
                return new Marker({ element, anchor: 'center' }).setLngLat([longitude, latitude]).addTo(map);
            });
    });
}

/** Points are [lon, lat] pairs; cover ({ right } or { bottom }, in px) is the part of the map a panel lies over. */
export function fitToPoints(points, cover = {}) {
    if (points.length === 0) return;
    viewChosen = true;
    showBounds(boundsOf(points), cover, isShown);
    endFirstViewWait();
}

/**
 * The page's first view: the bounds ([[west, south], [east, north]]), null if there are none. The map starts there, or
 * jumps there if it exists already, unless a search or the visitor has chosen another view meanwhile.
 */
export function showFirstView(bounds) {
    if (bounds && !viewChosen) showBounds(bounds, {}, false);
    endFirstViewWait();
}

function showBounds(bounds, cover, animate) {
    askedView = { bounds, cover };
    if (!map) return;
    // The map may have changed size in this same task, such as by the form folding (#468), and hears of it later
    map.resize();
    map.fitBounds(bounds, { ...fitOptions(map.getContainer(), cover), animate });
}

function fitOptions({ clientWidth, clientHeight }, cover) {
    return { padding: fitPadding({ width: clientWidth, height: clientHeight }, cover), maxZoom: FIT_MAX_ZOOM };
}

/** Flies to the position and shows html in a popup there, in place of the last one shown this way. */
export function showPlace(lat, lon, html) {
    viewChosen = true;
    onMap(() => {
        placePopup?.remove();
        map.flyTo({ center: [lon, lat], zoom: PLACE_ZOOM });
        placePopup = openPopup(map, [lon, lat], html);
    });
}
