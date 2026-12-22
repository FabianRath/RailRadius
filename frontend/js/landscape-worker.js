// Builds the admin landscape's terrain (#349) off the page's thread: takes the server's answer as bytes, so the page
// doesn't even parse it, posts its progress and, once, what the map draws. Then it answers requests for height tiles.
import { MAP_TILES_URL } from './config.js';
import {
    TILE_SIZE, boundsOf, elevationTile, flattenWater, heightField, heightScale, reliefPixels, thinned,
    withAloneKm,
} from './landscape-field.js';
import { waterMask, waterTilesOver } from './water-tiles.js';

const PROGRESS_INTERVAL_MS = 200;

let field = null;

self.onmessage = ({ data }) => {
    if (data.answer) build(data).catch(error => self.postMessage({ error: error.message }));
    else sendTile(data);
};

/** colours: [r, g, b] per level. */
async function build({ answer, colours }) {
    const { stations, stretches } = JSON.parse(new TextDecoder().decode(answer));
    if (stations.length === 0) {
        self.postMessage({ stations, stretches });
        return;
    }
    let posted = performance.now();
    field = heightField(stations, stretches, progress => {
        if (performance.now() - posted < PROGRESS_INTERVAL_MS) return;
        self.postMessage({ progress });
        posted = performance.now();
    });
    flattenWater(field, waterMask(field, await fetchWaterTiles(field)), stations);
    const relief = await createImageBitmap(
        new ImageData(reliefPixels(field, colours, heightScale(stations)), field.width, field.height));
    // No more detail than the relief under them: all their points would freeze the page for a second on full data
    const tracks = stretches.map(stretch => ({ ...stretch, points: thinned(stretch.points, field.cellKm) }));
    self.postMessage({ stations: withAloneKm(stations), stretches: tracks, bounds: boundsOf(field), relief }, [relief]);
}

/** Without a tile its part of the sea keeps its slopes, which is better than no landscape. */
async function fetchWaterTiles(grid) {
    try {
        const { tiles: [template] } = await (await fetchOk(MAP_TILES_URL)).json();
        const tiles = await Promise.all(waterTilesOver(grid).map(tile => fetchWaterTile(template, tile)));
        return tiles.filter(tile => tile !== null);
    } catch (error) {
        console.warn('The landscape keeps slopes on the water, as the map tiles did not load:', error);
        return [];
    }
}

async function fetchWaterTile(template, [z, x, y]) {
    try {
        const response = await fetchOk(template.replace('{z}', z).replace('{x}', x).replace('{y}', y));
        return { z, x, y, bytes: new Uint8Array(await response.arrayBuffer()) };
    } catch (error) {
        console.warn(`The landscape keeps slopes on the water of map tile ${z}/${x}/${y}:`, error);
        return null;
    }
}

async function fetchOk(url) {
    const response = await fetch(url);
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    return response;
}

async function sendTile({ tile, z, x, y }) {
    const heights = await createImageBitmap(new ImageData(elevationTile(field, z, x, y), TILE_SIZE, TILE_SIZE));
    self.postMessage({ tile, heights }, [heights]);
}
