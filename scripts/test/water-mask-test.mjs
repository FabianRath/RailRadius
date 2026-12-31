// Checks scripts/water-mask.mjs (#464) without the map's tiles: its grid covers the landscape's box, and the bytes it
// writes are the recorded ones that the server's WaterMaskTest reads.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';
import { BOX, encodeWaterMask, maskGrid } from '../water-mask.mjs';

const root = new URL('../../', import.meta.url);

test('the mask reaches beyond the box of the landscape on every side', async () => {
    const java = await readFile(new URL('backend/src/main/java/com/railradius/service/AdminLandscapeView.java', root),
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
