// Checks scripts/water-mask.mjs (#464) without the built map: its grid covers the landscape's box, the bytes it
// writes are the recorded ones that the server's WaterMaskTest reads, and it takes the sea and large lakes from a tile
// file of its own making.
import assert from 'node:assert/strict';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { brotliCompressSync, gunzipSync } from 'node:zlib';
import { tileId, Writer } from '../base-tiles/pmtiles.mjs';
import { BOX, encodeWaterMask, maskGrid, writeWaterMask } from '../water-mask.mjs';

const root = new URL('../../', import.meta.url);

test('the mask reaches beyond the box of the landscape on every side', async () => {
    const java = await readFile(new URL('backend/src/main/java/com/railradius/service/LandscapeNetwork.java', root),
        'utf8');
    const limit = name => Number(java.match(new RegExp(`${name} = (-?[\\d.]+);`))[1]);

    assert.ok(BOX.south < limit('MIN_LAT') && BOX.north > limit('MAX_LAT'));
    assert.ok(BOX.west < limit('MIN_LON') && BOX.east > limit('MAX_LON'));
    const { cellKm, width, height } = maskGrid();
    assert.ok(cellKm < 1 && width * height > 0);
});

test('writes the bytes of the recorded sample', async () => {
    const sample = JSON.parse(await readFile(new URL('backend/src/test/resources/water-mask-sample.json', root)));
    const { width, height } = sample.grid;
    const mask = Uint8Array.from({ length: width * height }, (_, i) => sample.water.includes(i) ? 1 : 0);

    assert.equal(encodeWaterMask(sample.grid, mask).toString('hex'), sample.hex);
});

const EXTENT = 4096;
// A tile of zoom 6 in the middle of the box, 512 of the mask's cells wide, so that a cell is 8 of its units
const [Z, X, Y] = [6, 33, 21];
const UNITS_PER_CELL = 8;

const varint = value => value < 128 ? [value] : [value % 128 | 128, ...varint(Math.floor(value / 128))];
const field = (number, bytes) => [...varint(number * 8 + 2), ...varint(bytes.length), ...bytes];
const zigzag = value => varint(value < 0 ? -2 * value - 1 : 2 * value);

/** A vector tile layer of squares, each [left, top, size] in the mask's cells from the tile's corner. */
function layerOfSquares(name, squares) {
    const features = squares.map(square => {
        const [left, top, size] = square.map(cells => cells * UNITS_PER_CELL);
        // MoveTo the corner, LineTo the other three, ClosePath; each square in a feature of its own
        const geometry = [9, ...zigzag(left), ...zigzag(top), 26, ...zigzag(size), ...zigzag(0), ...zigzag(0),
            ...zigzag(size), ...zigzag(-size), ...zigzag(0), 15];
        return field(2, [3 * 8, 3, ...field(4, geometry)]);
    });
    return field(3, [...field(1, [...Buffer.from(name)]), ...features.flat(), 5 * 8, ...varint(EXTENT)]);
}

function tileFile(path, bytes, bounds) {
    const writer = new Writer(path);
    writer.add(tileId(Z, X, Y), 1, writer.store(brotliCompressSync(Buffer.from(bytes))));
    writer.finish({ minZoom: 0, maxZoom: 14, bounds, metadata: {} });
}

async function withFolder(run) {
    const folder = await mkdtemp(join(tmpdir(), 'water-mask-'));
    try {
        await run(folder);
    } finally {
        await rm(folder, { recursive: true });
    }
}

test('takes large water of the sea and lakes, and neither small water nor rivers', () => withFolder(async folder => {
    const tiles = join(folder, 'base.pmtiles');
    tileFile(tiles, [...layerOfSquares('water', [[100, 100, 40], [300, 300, 5]]),
        ...layerOfSquares('river_pond', [[200, 200, 40]])], [-180, -85, 180, 85]);
    await writeWaterMask(join(folder, 'mask.bin'), tiles);

    const bytes = gunzipSync(await readFile(join(folder, 'mask.bin')));
    const { left, top, cell, width } = maskGrid();
    // The mask's cell at so many cells from the tile's corner
    const isWater = (across, down) => {
        const column = Math.round((X / 2 ** Z - left) / cell) + across;
        const row = Math.round((Y / 2 ** Z - top) / cell) + down;
        const index = row * width + column;
        return (bytes[36 + (index >> 3)] >> (index & 7) & 1) === 1;
    };
    assert.ok(isWater(120, 120), 'the large water');
    assert.ok(!isWater(302, 302), 'the small water');
    assert.ok(!isWater(220, 220), 'the river');
    assert.ok(!isWater(10, 10), 'the land');
}));

test('refuses a tile file that does not reach over the whole box', () => withFolder(async folder => {
    const tiles = join(folder, 'dev.pmtiles');
    tileFile(tiles, layerOfSquares('water', [[100, 100, 40]]), [9.5, 45.7, 22.9, 49.6]);

    await assert.rejects(writeWaterMask(join(folder, 'mask.bin'), tiles), /needs the world's file/);
}));
