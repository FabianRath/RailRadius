// Writes backend/data/water-mask.bin, the sea and large lakes under the landscape (#464), from the z6 tiles of the
// base map's world file (backend/data/base-tiles.pmtiles, scripts/base-tiles.sh world). The coast moves little: run it
// when lib/water-tiles.mjs changes, then deploy it with scripts/deploy.sh data.
// Usage: node scripts/water-mask.mjs [mask file [tile file]]
import { mkdir, rename, writeFile } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { gzipSync } from 'node:zlib';
import { EARTH_KM } from '../frontend/js/region-rules.js';
import { Archive } from './base-tiles/pmtiles.mjs';
import { WATER_ZOOM, waterMask, waterTilesOver } from './lib/water-tiles.mjs';

const FORMAT = 1;
const HEADER_BYTES = 36;
// The landscape's box (LandscapeNetwork) with room for the terrain's margin and tracks that swing out
export const BOX = { west: -13, east: 42, south: 34.5, north: 73.5 };
// In Mercator units: about 0.7 km in the middle of the box, finer than the terrain's cells of about 1 km
const CELL = 1 / 32768;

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

/**
 * The tiles under the grid that the file has; where it has none within its bounds, there is land. A file that does not
 * reach over the whole box, or not to the mask's zoom, ends the run, as a mask with a hole must not be deployed.
 */
function readTiles(file, grid) {
    const archive = new Archive(file);
    const [west, south, east, north] = archive.bounds;
    if (west > BOX.west || south > BOX.south || east < BOX.east || north < BOX.north || archive.maxZoom < WATER_ZOOM) {
        throw new Error(`${file} does not hold zoom ${WATER_ZOOM} of the whole box: the mask needs the world's file`);
    }
    const tiles = waterTilesOver(grid).flatMap(([z, x, y]) => {
        const bytes = archive.tile(z, x, y);
        return bytes ? [{ z, x, y, bytes }] : [];
    });
    archive.close();
    return tiles;
}

/** Writes the mask of the tile file's water to `file`. */
export async function writeWaterMask(file, tileFile) {
    const grid = maskGrid();
    const tiles = readTiles(tileFile, grid);
    const gzipped = gzipSync(encodeWaterMask(grid, waterMask(grid, tiles)), { level: 9 });
    await mkdir(dirname(file), { recursive: true });
    await writeFile(`${file}.part`, gzipped);
    await rename(`${file}.part`, file);
    console.log(`${file}: ${grid.width} x ${grid.height} cells from ${tiles.length} tiles, `
        + `${(gzipped.length / 1e6).toFixed(2)} MB`);
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
    const data = `${dirname(dirname(fileURLToPath(import.meta.url)))}/backend/data`;
    await writeWaterMask(resolve(process.argv[2] ?? `${data}/water-mask.bin`),
        resolve(process.argv[3] ?? `${data}/base-tiles.pmtiles`));
}
