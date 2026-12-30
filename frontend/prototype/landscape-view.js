// PROTOTYPE: the landscape as a page of its own, from the finished files of build.mjs.
import { LEVELS, nearestStation } from '../js/landscape-field.js';
import { heightTileOf, landscapeStyle } from '../js/landscape-style.js';
import { loadMapLibrary } from '../js/map-loading.js';
import { addHoverLabel, POPUP_MAX_WIDTH } from '../js/map-popups.js';
import { fmtNumber } from '../js/i18n.js';
import { cssVar, hexToRgb } from '../js/util.js';
import { say } from './texts.js';

const HIT_DISTANCE_PX = 14;
const STATION_ZOOM = 8.5;
const TILT = { pitch: 55, bearing: -12 };
// Where this prototype's seven countries lie, as the admin panel's landscape opens on central Europe
const HOME = [[6.5, 45.4], [23, 53.6]];

let terrain = null;
let view = null;
let heightFactor = 1;
let picked = null;
const pendingTiles = new Map();
let tileCount = 0;

/** Downloads and paints the terrain, off the page's thread; safe to call early and often. */
export function prefetchLandscape() {
    terrain ??= new Promise((resolve, reject) => {
        const worker = new Worker(new URL('./terrain-worker.js', import.meta.url), { type: 'module' });
        worker.onerror = event => reject(new Error(event.message));
        worker.onmessage = ({ data }) => {
            if (data.error) reject(new Error(data.error));
            else if (data.heights) {
                pendingTiles.get(data.tile)?.(data.heights);
                pendingTiles.delete(data.tile);
            } else resolve({ ...data, worker });
        };
        worker.postMessage({ colours: LEVELS.map((level, index) => hexToRgb(cssVar(`--landscape-${index}`))) });
    });
    return terrain;
}

/** Resolves to the live view once its mountains stand; the container must have its size. */
export function openLandscape(container) {
    view ??= createView(container);
    return view;
}

async function createView(container) {
    const [{ stations, stretches, bounds, relief, worker }, { createLandscapeMap }] = await Promise.all([
        prefetchLandscape(), import('../js/map-landscape.js'), loadMapLibrary()]);
    const canvas = document.createElement('canvas');
    canvas.width = relief.width;
    canvas.height = relief.height;
    canvas.getContext('bitmaprenderer').transferFromImageBitmap(relief);
    const colour = name => cssVar(`--landscape-${name}`);
    const landscape = createLandscapeMap(container, {
        style: landscapeStyle({ stations, stretches, bounds, relief: canvas, colours: {
            land: colour(0), water: colour('water'), rail: colour('rail'), border: colour('border'),
            label: colour('label'), labelHalo: colour('label-halo'), sky: colour('sky'), horizon: colour('horizon') } }),
        home: HOME,
        loadTile: url => new Promise(resolve => {
            const [z, x, y] = heightTileOf(url);
            const tile = tileCount++;
            pendingTiles.set(tile, resolve);
            worker.postMessage({ tile, z, x, y });
        }),
        heightFactor: () => heightFactor,
        labelAt: (place, kmPerPx) => labelOf(nearestStation(stations, place, HIT_DISTANCE_PX * kmPerPx)),
    });
    await new Promise(resolve => landscape.map.once('idle', resolve));
    container.classList.add('is-drawn');
    performance.mark('landscape-drawn');
    return {
        map: landscape.map, stations,
        showHome() {
            unpick();
            landscape.showHome();
        },
        setHeight(factor) {
            heightFactor = factor;
            landscape.updateHeight();
        },
        flyTo(station) {
            unpick();
            const { longitude, latitude, text } = labelOf(station);
            picked = addHoverLabel(landscape.map, [longitude, latitude], text, POPUP_MAX_WIDTH);
            landscape.map.flyTo({ center: [longitude, latitude], zoom: STATION_ZOOM, ...TILT, duration: 1600 });
        },
    };
}

function unpick() {
    picked?.remove();
    picked = null;
}

function labelOf(station) {
    if (!station) return null;
    const { name, longitude, latitude, trainsPerDay } = station;
    return { longitude, latitude, text: `${name}: ${say('trains')(fmtNumber(Math.round(trainsPerDay)))}` };
}
