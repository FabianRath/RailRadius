// Checks scripts/water-mask.mjs (#464) without the built map: its grid covers the landscape's box, the bytes it
// writes are the recorded ones that the server's WaterMaskTest reads, and it reads the water from a tile file made here.
import assert from 'node:assert/strict';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { brotliCompressSync, gunzipSync } from 'node:zlib';
import { tileId, Writer } from '../base-tiles/pmtiles.mjs';
import { BOX, encodeWaterMask, maskGrid, writeWaterMask } from '../water-mask.mjs';
import { CELLS, square, vectorTile } from './mvt-fixture.mjs';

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

// A tile of zoom 6 in the middle of the box
const [Z, X, Y] = [6, 33, 21];
const water = vectorTile([{ kind: 'lake', rings: [square(8, 8, 16)] }]);

function tileFile(path, bounds) {
    const writer = new Writer(path);
    writer.add(tileId(Z, X, Y), 1, writer.store(brotliCompressSync(water)));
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

test('reads the water from the tile file, with land where it has no tile', () => withFolder(async folder => {
    const tiles = join(folder, 'base.pmtiles');
    tileFile(tiles, [-180, -85, 180, 85]);
    await writeWaterMask(join(folder, 'mask.bin'), tiles);

    const bytes = gunzipSync(await readFile(join(folder, 'mask.bin')));
    const { left, top, cell, width } = maskGrid();
    // The mask's cell at so many of the fixture's cells from the corner of the tile `across` to the east
    const isWater = (across, x, y) => {
        const at = (tile, share, start) => Math.round(((tile + share / CELLS) / 2 ** Z - start) / cell);
        const index = at(Y, y, top) * width + at(X + across, x, left);
        return (bytes[36 + (index >> 3)] >> (index & 7) & 1) === 1;
    };
    assert.ok(isWater(0, 16, 16), 'the water');
    assert.ok(!isWater(0, 40, 40), 'the land beside it');
    assert.ok(!isWater(1, 16, 16), 'the tile the file lacks');
}));

test('refuses a tile file that does not reach over the whole box', () => withFolder(async folder => {
    const tiles = join(folder, 'dev.pmtiles');
    tileFile(tiles, [9.5, 45.7, 22.9, 49.6]);

    await assert.rejects(writeWaterMask(join(folder, 'mask.bin'), tiles), /needs the world's file/);
}));
