import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import { drawGlyph, glyphFile, unpackGlyphs } from '../js/glyph-outlines.js';

const read = async path => new Uint8Array(await readFile(new URL(path, import.meta.url)));
const load = async file => unpackGlyphs(await read(`../vendor/v2/glyphs-1/${file}`));
const code = character => character.codePointAt(0);

test('the files have the letters of the names on the maps, and no letter twice', async () => {
    const [core, more, cyrillic] = [await load('core.bin'), await load('more.bin'), await load('cyrillic.bin')];

    // Poland, Romania, Vietnam and Ukraine, and the dashes and apostrophes station names hold
    for (const character of 'Aaz09ŁłŻężȘșȚțĂăĐđƯơẾệạỹİğ–’') assert.ok(core.has(code(character)), character);
    for (const character of 'РоздільнаІЖЇҐ') assert.ok(cyrillic.has(code(character)), character);
    assert.deepEqual([...more.keys()].filter(letter => core.has(letter)), []);
});

// host-letters.json: entries of the map host's files of the same font (Noto Sans Regular, 0-255 to 512-767)
test('letters are drawn as the map host draws them', async () => {
    const core = await load('core.bin');
    const stored = JSON.parse(await readFile(new URL('fixtures/host-letters.json', import.meta.url), 'utf8'));

    for (const [character, expected] of Object.entries(stored)) {
        const { bitmap, ...measures } = drawGlyph(core.get(code(character)));
        // + 0: rounding a small negative edge leaves -0
        assert.deepEqual({ ...measures, left: measures.left + 0, bitmap: Buffer.from(bitmap).toString('base64') },
            expected, character);
    }
});

test('a space has a width and no picture', async () => {
    const space = drawGlyph((await load('core.bin')).get(code(' ')));

    assert.deepEqual([space.width, space.bitmap.length, space.advance > 0], [0, 0, true]);
});

test('the file for MapLibre holds each letter under its code', async () => {
    const letter = { code: code('-'), ...drawGlyph((await load('core.bin')).get(code('-'))) };

    const [[fontField, font]] = fields(new Uint8Array(glyphFile([letter])));
    const [, glyph] = fields(font).find(([field]) => field === 3);
    const values = Object.fromEntries(fields(glyph));

    assert.equal(fontField, 1);
    assert.deepEqual([values[1], values[3], values[4], values[7]], [letter.code, letter.width, letter.height,
        letter.advance]);
    assert.deepEqual(values[2], letter.bitmap);
});

test('a cut-off file or an error page in a file\'s place is refused', async () => {
    const bytes = await read('../vendor/v2/glyphs-1/core.bin');

    assert.throws(() => unpackGlyphs(bytes.subarray(0, bytes.length / 2)), /Damaged/);
    assert.throws(() => unpackGlyphs(new TextEncoder().encode('<!DOCTYPE html><p>Bad gateway</p>')), /Damaged/);
    assert.throws(() => unpackGlyphs(new Uint8Array([200])), /Damaged/);
});

/** [field number, number or bytes] of a protocol buffer message. */
function fields(bytes) {
    let at = 0;
    const varint = () => {
        let value = 0;
        for (let shift = 0; ; shift += 7) {
            value += (bytes[at] & 127) * 2 ** shift;
            if (bytes[at++] < 128) return value;
        }
    };
    const found = [];
    while (at < bytes.length) {
        const tag = varint();
        const value = varint();
        found.push([tag >> 3, tag & 7 ? bytes.subarray(at, at += value) : value]);
    }
    return found;
}
