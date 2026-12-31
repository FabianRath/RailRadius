// Writes backend/data/water-mask.bin, the sea and large lakes under the landscape (#464), from the z6 tiles of the map
// (OpenFreeMap), so the server builds its terrain without another host. The coast moves little: run it when
// lib/water-tiles.mjs changes, then deploy it with scripts/deploy.sh data.
// Usage: node scripts/water-mask.mjs [file]
import { mkdir, rename, writeFile } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { gzipSync } from 'node:zlib';
import { MAP_TILES_URL } from '../frontend/js/config.js';
import { EARTH_KM } from '../frontend/js/region-rules.js';
import { waterMask, waterTilesOver } from './lib/water-tiles.mjs';

const FORMAT = 1;
const HEADER_BYTES = 36;
// The landscape's box (LandscapeNetwork) with room for the terrain's margin and tracks that swing out
export const BOX = { west: -13, east: 42, south: 34.5, north: 73.5 };
// In Mercator units: about 0.7 km in the middle of the box, finer than the terrain's cells of about 1 km
const CELL = 1 / 32768;
const PARALLEL_DOWNLOADS = 8;

// Web Mercator from 0 to 1 over the world, y southwards, as the server's grid lies (LandscapeField)
const mercatorX = longitude => (longitude + 180) / 360;
const mercatorY = latitude => 0.5 - Math.log(Math.tan(Math.PI / 4 + latitude * Math.PI / 360)) / (2 * Math.PI);

/** The mask's grid over the box. */
export function maskGrid() {
    const left = mercatorX(BOX.west);
    const top = mercatorY(BOX.north);
    const latitude = (BOX.south + BOX.north) / 2;
    return {
        left, top, cell: CELL,
        width: Math.ceil((mercatorX(BOX.east) - left) / CELL),
        height: Math.ceil((mercatorY(BOX.south) - top) / CELL),
        cellKm: CELL * EARTH_KM * Math.cos(latitude * Math.PI / 180),
    };
}

/**
 * The file's bytes before gzip: little-endian format (int32), width, height (int32), left, top, cell (float64,
 * Mercator units), then one bit per cell, row by row, the lowest bit first; 1 is water.
 */
export function encodeWaterMask({ left, top, cell, width, height }, mask) {
    const bytes = Buffer.alloc(HEADER_BYTES + Math.ceil(width * height / 8));
    [FORMAT, width, height].forEach((number, index) => bytes.writeInt32LE(number, 4 * index));
    [left, top, cell].forEach((number, index) => bytes.writeDoubleLE(number, 12 + 8 * index));
    for (let i = 0; i < width * height; i++) {
        if (mask[i]) bytes[HEADER_BYTES + (i >> 3)] |= 1 << (i & 7);
    }
    return bytes;
}

async function fetchOk(url) {
    const response = await fetch(url);
    if (!response.ok) throw new Error(`HTTP ${response.status} for ${url}`);
    return response;
}

/** Every tile under the grid; one that fails ends the run, as a mask with a hole must not be deployed. */
async function fetchTiles(grid) {
    const { tiles: [template] } = await (await fetchOk(MAP_TILES_URL)).json();
    const waiting = waterTilesOver(grid);
    const tiles = [];
    async function download() {
        for (let next = waiting.pop(); next; next = waiting.pop()) {
            const [z, x, y] = next;
            const url = template.replace('{z}', z).replace('{x}', x).replace('{y}', y);
            tiles.push({ z, x, y, bytes: new Uint8Array(await (await fetchOk(url)).arrayBuffer()) });
        }
    }
    await Promise.all(Array.from({ length: PARALLEL_DOWNLOADS }, download));
    return tiles;
}

async function write(file) {
    const grid = maskGrid();
    const tiles = await fetchTiles(grid);
    const gzipped = gzipSync(encodeWaterMask(grid, waterMask(grid, tiles)), { level: 9 });
    await mkdir(dirname(file), { recursive: true });
    await writeFile(`${file}.part`, gzipped);
    await rename(`${file}.part`, file);
    console.log(`${file}: ${grid.width} x ${grid.height} cells from ${tiles.length} tiles, `
        + `${(gzipped.length / 1e6).toFixed(2)} MB`);
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
    const root = dirname(dirname(fileURLToPath(import.meta.url)));
    await write(resolve(process.argv[2] ?? `${root}/backend/data/water-mask.bin`));
}
