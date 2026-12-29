// The Network tab's landscape (#349): Europe as a relief in which stations are peaks and tracks are ridges, as high
// as their trains per day. The terrain is built in landscape-worker.js and shown by map-landscape.js.
import { fetchAdminLandscape } from './api.js';
import { LEVELS, nearestStation } from './landscape-field.js';
import { heightTileOf, landscapeStyle } from './landscape-style.js';
import { createLandscapeMap } from './map-landscape.js';
import { distanceKm } from './region-rules.js';
import { cssVar, hexToRgb } from './util.js';

const HIT_DISTANCE_PX = 14;
// All of Europe at once leaves the mountains too small to see, so a wide landscape opens on its busiest part
const WIDE_KM = 2500;
const WIDE_HOME = [[2, 45.5], [15.5, 51.8]];

const stage = document.getElementById('landscapeMap');
const status = document.getElementById('landscapeStatus');
const legend = document.getElementById('landscapeLegend');
const heightInput = document.getElementById('landscapeHeight');
const homeButton = document.getElementById('landscapeHome');
const refreshButton = document.getElementById('landscapeRefresh');

let worker = null;
// Built, but not on the map yet: a map needs the size of a visible element
let terrain = null;
let map = null;
// Height tiles the map waits for: how to resolve each, by its number
const pendingTiles = new Map();
let tileCount = 0;

export function initNetworkLandscape() {
    legend.innerHTML = '<li>Trains per day</li>' + LEVELS.map((level, index) =>
        `<li><span class="landscape-swatch landscape-swatch-${index}"></span>`
        + `${level}${index === LEVELS.length - 1 ? ' or more' : ''}</li>`).reverse().join('');
    refreshButton.addEventListener('click', refreshLandscape);
    homeButton.addEventListener('click', () => map?.showHome());
    heightInput.addEventListener('input', () => map?.updateHeight());
    new ResizeObserver(drawTerrain).observe(stage);
}

export function showNetworkLandscape() {
    if (worker === null && !refreshButton.disabled) refreshLandscape();
}

async function refreshLandscape() {
    refreshButton.disabled = true;
    clearLandscape();
    status.textContent = 'Counting trains and following the tracks… The first time after the server loaded its '
        + 'timetables this can take 10 seconds or more.';
    try {
        const answer = await fetchAdminLandscape();
        status.textContent = 'Building the terrain…';
        terrain = await buildTerrain(answer);
        if (terrain.stations.length === 0) {
            status.textContent = 'No trains in Europe: every timetable has expired or none is loaded.';
            terrain = null;
            return;
        }
        const { stations, stretches } = terrain;
        const straight = stretches.filter(stretch => !stretch.onTrack).length;
        status.textContent = `${stations.length.toLocaleString()} stations, ${stretches.length.toLocaleString()} `
            + `stretches of track, ${straight.toLocaleString()} of them drawn straight for lack of track data`;
        // Last, as a map that cannot be made replaces the text
        drawTerrain();
    } catch (error) {
        showFailure(error);
    } finally {
        refreshButton.disabled = false;
    }
}

function showFailure(error) {
    clearLandscape();
    status.textContent = `Landscape failed to load: ${error.message}`;
}

function clearLandscape() {
    map?.remove();
    worker?.terminate();
    pendingTiles.clear();
    map = null;
    worker = null;
    terrain = null;
    legend.hidden = true;
}

/** Resolves to the worker's stations, stretches, bounds and painted relief; the worker then serves height tiles. */
function buildTerrain(answer) {
    worker = new Worker(new URL('./landscape-worker.js', import.meta.url), { type: 'module' });
    return new Promise((resolve, reject) => {
        worker.onerror = event => reject(new Error(event.message || 'its worker did not start'));
        worker.onmessage = ({ data }) => {
            if (data.error) reject(new Error(data.error));
            else if (data.heights) receiveTile(data);
            else if (data.stations) resolve(data);
            else status.textContent = `Building the terrain… ${Math.round(100 * data.progress)} %`;
        };
        worker.postMessage({ answer, colours: LEVELS.map((level, index) => hexToRgb(cssVar(`--landscape-${index}`))) },
            [answer]);
    });
}

function loadHeightTile(url) {
    const [z, x, y] = heightTileOf(url);
    return new Promise(resolve => {
        const tile = tileCount++;
        pendingTiles.set(tile, resolve);
        worker.postMessage({ tile, z, x, y });
    });
}

function receiveTile({ tile, heights }) {
    pendingTiles.get(tile)?.(heights);
    pendingTiles.delete(tile);
}

function drawTerrain() {
    if (map || !terrain || stage.clientWidth === 0) return;
    // Also called by the pane's ResizeObserver, long after the load
    try {
        createMap();
    } catch (error) {
        showFailure(error);
    }
}

function createMap() {
    const { stations, stretches, bounds, relief } = terrain;
    const canvas = document.createElement('canvas');
    canvas.width = relief.width;
    canvas.height = relief.height;
    canvas.getContext('bitmaprenderer').transferFromImageBitmap(relief);
    map = createLandscapeMap(stage, {
        style: landscapeStyle({ stations, stretches, bounds, relief: canvas, colours: styleColours() }),
        home: homeOf(bounds),
        loadTile: loadHeightTile,
        heightFactor: () => Number(heightInput.value),
        labelAt: (place, kmPerPx) => labelOf(nearestStation(stations, place, HIT_DISTANCE_PX * kmPerPx)),
    });
    legend.hidden = false;
}

function styleColours() {
    const colour = name => cssVar(`--landscape-${name}`);
    return {
        land: colour(0), water: colour('water'), rail: colour('rail'), border: colour('border'),
        label: colour('label'), labelHalo: colour('label-halo'), sky: colour('sky'), horizon: colour('horizon'),
    };
}

function homeOf(bounds) {
    const [[west, south], [east, north]] = bounds;
    const latitude = (south + north) / 2;
    const widthKm = distanceKm({ longitude: west, latitude }, { longitude: east, latitude });
    return widthKm > WIDE_KM ? WIDE_HOME : bounds;
}

function labelOf(station) {
    if (!station) return null;
    const trains = Math.round(station.trainsPerDay);
    const text = trains === 0 ? 'less than one train a day'
        : `${trains.toLocaleString()} ${trains === 1 ? 'train' : 'trains'} a day`;
    return { longitude: station.longitude, latitude: station.latitude, text: `${station.name}: ${text}` };
}
