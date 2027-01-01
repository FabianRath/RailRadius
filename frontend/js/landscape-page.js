// The landscape page (#465): Europe as a relief in which stations are peaks and tracks are ridges, as high as their
// trains per day, from the files the server built ahead (#464). The coarse heights are shown first, then the full ones
// take their place.
import { fetchLandscapeStations, fetchStation, fetchTiles } from './api.js';
import { LEVELS, heightScale, nearestStation } from './landscape-field.js';
import { parseLandscape, reliefBounds, stationLabel, trainsText } from './landscape-page-rules.js';
import { heightTileOf, landscapeStyle, stationData, trackData } from './landscape-style.js';
import { createLandscapeMap, landscapeColours, reliefColours } from './map-landscape.js';
import { loadMapLibrary } from './map-loading.js';
import { baseSource } from './map-base.js';
import { linkedIndex, queryOfStation, stationOfAddress } from './graph-page-rules.js';
import { pageAddress, setPageQuery } from './page-address.js';
import { queryOf } from './pages.js';
import { carry } from './station-carry.js';
import { stationMatcher } from './station-field-rules.js';
import { initStationField } from './station-field.js';
import { isUpdatingTimetables } from './server-status.js';
import { stationName } from './station-names.js';
import { fmtNumber, t } from './i18n.js';
import { escapeHtml } from './util.js';

// Where the trains are: all of Europe, which the grid covers, leaves the mountains too small to see
const HOME = [[2, 45.5], [15.5, 51.8]];
// A finger hits less exactly than a mouse
const HIT_PX = { mouse: 14, touch: 24 };

const stage = document.getElementById('landscapeStage');
const message = document.getElementById('landscapeMessage');
const stationInput = document.getElementById('landscapeStation');
const heightInput = document.getElementById('landscapeSlider');
const wholeButton = document.getElementById('landscapeWhole');
const page = stage.closest('.page');

let files = null;
// The worker that serves the height tiles, and the one that loads the finer file meanwhile
let worker = null;
let finer = null;
// The map, once the coarse relief is painted, and the canvas it shows with its grid's width
let view = null;
let canvas = null;
let shownWidth = 0;
let library = null;
// The base map's TileJSON, or null without it
let baseTiles = null;
let stations = [];
let stretches = [];
let field = null;
// Height tiles the map waits for: what was asked and how to resolve it, by its number
const pendingTiles = new Map();
let tileCount = 0;
// Set once the visitor has picked a station, which the address's then must not override
let picked = false;
let stationsFailed = false;
let shown = false;
// The station that came along from another page and waits for the stations
let arrived = null;
// The theme changed while another page was shown
let repaintPending = false;

/**
 * `pending` is the pending /api/landscape, `names` resolves once station names are set and `stationId` is that of a
 * station which came along from another page, if one did.
 */
export async function initLandscapePage(pending, names, stationId = null) {
    arrived = stationId;
    showMessage(t('landscape.loading'));
    renderScale();
    try {
        files = await pending;
    } catch (error) {
        console.error('Landscape request failed:', error);
    }
    if (!files) {
        const reason = files === null ? 'landscape.notReady' : 'landscape.failed';
        showMessage(t(await isUpdatingTimetables() ? 'landscape.updating' : reason));
        return;
    }
    baseTiles = fetchTiles('base');
    library = loadMapLibrary();
    // Caught where it is awaited, with the first relief
    library.catch(() => {});
    worker = startWorker(files.coarse.path);
    showStations(names);
}

/** The page is shown again: with a station that came along (#467), or as it was left. */
export function showLandscapeAgain(stationId) {
    if (repaintPending) repaint();
    if (!stationId) return;
    arrived = stationId;
    // Else once the stations are there
    if (field) openArrived();
}

/** A worker that loads the heights file at `path`, paints it and serves its height tiles. */
function startWorker(path) {
    const started = new Worker(new URL('./relief-worker.js', import.meta.url), { type: 'module' });
    started.onerror = event => showFailure(new Error(event.message || 'The relief worker did not start'));
    started.onmessage = ({ data }) => {
        if (data.error) showFailure(new Error(data.error));
        else if (data.heights) receiveTile(data);
        else showRelief(data, started).catch(showFailure);
    };
    started.postMessage({ path, colours: reliefColours() });
    return started;
}

/** Without a first relief there is no page; a later failure leaves the coarse one. */
async function showFailure(error) {
    console.error('Landscape failed:', error);
    if (view) showMessage(t('landscape.coarseOnly'));
    else showMessage(t(await isUpdatingTimetables() ? 'landscape.updating' : 'landscape.failed'));
}

/** A painted relief: the first makes the map, a finer one takes its place, the same size again is a new theme. */
async function showRelief({ grid, relief }, from) {
    await library;
    const isRepaint = grid.width === shownWidth;
    if (!isRepaint) canvas = document.createElement('canvas');
    canvas.width = grid.width;
    canvas.height = grid.height;
    canvas.getContext('bitmaprenderer').transferFromImageBitmap(relief);
    shownWidth = grid.width;
    if (isRepaint) view.recolour(landscapeColours());
    else if (view) takeOver(from, grid);
    else createView(grid);
}

/** The finer file's worker takes over: it gets the tiles still waited for, and its picture goes onto the map. */
function takeOver(from, grid) {
    worker.terminate();
    worker = from;
    finer = null;
    pendingTiles.forEach(({ request }) => worker.postMessage(request));
    view.refine(canvas, reliefBounds(grid));
}

function createView(grid) {
    try {
        view = createLandscapeMap(stage, {
            style: landscapeStyle({ bounds: reliefBounds(grid), relief: canvas, colours: landscapeColours() }),
            home: HOME,
            loadTile: loadHeightTile,
            heightFactor: () => Number(heightInput.value),
            labelAt,
            onPick: station => remember(station),
            attribution: `<a href="${escapeHtml(t('about.legalPage'))}">${escapeHtml(t('map.legal'))}</a>`,
            locale: {
                'NavigationControl.ZoomIn': t('map.zoomIn'), 'NavigationControl.ZoomOut': t('map.zoomOut'),
                'Map.Title': t('landscape.map'),
            },
            viewTitles: { fromAbove: t('landscape.fromAbove'), tilt: t('landscape.tilt') },
        });
    } catch (error) {
        console.error('The landscape\'s map could not be made:', error);
        worker.terminate();
        showMessage(t('landscape.noWebGl'));
        return;
    }
    baseTiles.then(tiles => tiles && view.addBaseMap(baseSource(tiles, location.origin)));
    showMessage(stationsFailed ? t('landscape.stationsFailed') : '');
    heightInput.disabled = false;
    wholeButton.disabled = false;
    heightInput.addEventListener('input', view.updateHeight);
    wholeButton.addEventListener('click', view.showHome);
    new MutationObserver(() => {
        // Painting and uploading all of Europe's cells waits until the page is shown
        if (page.inert) repaintPending = true;
        else repaint();
    }).observe(document.documentElement, { attributeFilter: ['data-theme'] });
    // Only then, so that neither painting the full file nor cutting the tracks into tiles delays the first view
    view.whenShown(() => {
        shown = true;
        performance.mark('landscape-shown');
        finer = startWorker(files.full.path);
        drawStations();
    });
}

function repaint() {
    repaintPending = false;
    worker.postMessage({ colours: reliefColours() });
    finer?.postMessage({ colours: reliefColours() });
}

/** Loads the stations and tracks, which join the relief when both are there, and opens the field to them. */
async function showStations(names) {
    try {
        const [answer] = await Promise.all([fetchLandscapeStations(files.stations.path), names]);
        ({ stations, stretches } = parseLandscape(answer));
    } catch (error) {
        console.error('The landscape\'s stations did not load:', error);
        stationsFailed = true;
        showMessage(t('landscape.stationsFailed'));
        return;
    }
    stations = stations.map(station =>
        ({ ...station, name: stationName(station.id, station.name), feedName: station.name }));
    document.getElementById('landscapeCount').textContent = fmtNumber(stations.length);
    document.getElementById('landscapeCountUnit').textContent = t('board.stations', { count: stations.length });
    drawStations();
}

/** Once both the first view and the stations are there, in whichever order they came. */
function drawStations() {
    if (!shown || stations.length === 0 || field) return;
    const heightOf = heightScale(stations);
    view.setData('tracks', trackData(stretches, heightOf));
    view.setData('stations', stationData(stations, heightOf));
    // The map has them now
    stretches = [];
    initField();
    if (arrived) openArrived();
    else openLinkedStation();
}

function initField() {
    // Found by the name in the page's language, which it shows, and by the timetable's
    const names = stations.map(({ name, feedName }) => [name, feedName]);
    field = initStationField(
        { input: stationInput, results: document.getElementById('landscapeResults') },
        {
            matches: stationMatcher(names, stations.map(station => station.trainsPerDay)),
            describe: index => ({ name: stations[index].name, detail: trainsText(stations[index].trainsPerDay) }),
            pick: index => flyTo(index, true),
        });
    stationInput.disabled = false;
}

/** A station that came along from another page: flown to, without a word if it has no mountain here. */
function openArrived() {
    const index = stations.findIndex(({ id }) => id === arrived);
    arrived = null;
    if (index < 0) return;
    showMessage('');
    flyTo(index, false);
    setPageQuery('landscape', queryOfStation(stations[index].id));
}

async function openLinkedStation() {
    const wanted = stationOfAddress(queryOf(pageAddress('landscape')));
    if (wanted === null) return;
    const indexOfId = new Map(stations.map(({ id }, index) => [id, index]));
    const index = await linkedIndex(wanted, indexOfId, fetchStation);
    if (picked) return;
    if (index === undefined) {
        showMessage(t('landscape.notFound'));
        return;
    }
    // A shared link names a station on purpose, so it goes on to the other pages too
    carry.chose('landscape', stations[index].id);
    flyTo(index, false);
}

/** `chosen` is the visitor's own pick, which the address follows; a link's stays as it is written. */
function flyTo(index, chosen) {
    if (chosen) remember(stations[index]);
    else field.show(stations[index].name);
    view.flyTo({ ...stationLabel(stations[index]), station: stations[index] });
}

/** The visitor's own pick, which the address follows, so the view can be shared, and which comes along. */
function remember(station) {
    picked = true;
    setPageQuery('landscape', queryOfStation(station.id));
    carry.chose('landscape', station.id);
    field.show(station.name);
    showMessage('');
}

function labelAt(place, kmPerPx, pointer) {
    const station = nearestStation(stations, place, HIT_PX[pointer] * kmPerPx);
    return station && { ...stationLabel(station), station };
}

function loadHeightTile(url) {
    const [z, x, y] = heightTileOf(url);
    return new Promise(resolve => {
        const request = { tile: tileCount++, z, x, y };
        pendingTiles.set(request.tile, { request, resolve });
        worker.postMessage(request);
    });
}

function receiveTile({ tile, heights }) {
    pendingTiles.get(tile)?.resolve(heights);
    pendingTiles.delete(tile);
}

function renderScale() {
    document.getElementById('landscapeScale').innerHTML = LEVELS.map((level, index) =>
        `<li><span class="landscape-swatch landscape-swatch-${index}"></span>`
        + `${fmtNumber(level)}${index === LEVELS.length - 1 ? '+' : ''}</li>`).join('');
}

function showMessage(text) {
    message.textContent = text;
    message.hidden = !text;
}
