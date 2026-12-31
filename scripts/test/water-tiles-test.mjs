// Checks scripts/lib/water-tiles.mjs (#371), the water under the landscape, on tiles made here.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { waterMask, waterTilesOver } from '../lib/water-tiles.mjs';

const EXTENT = 4096;
const TILE = { z: 6, x: 34, y: 20 };
// 64 x 64 cells of 1 km over the tile
const GRID = { left: TILE.x / 64, top: TILE.y / 64, cell: 1 / 64 / 64, width: 64, height: 64, cellKm: 1 };

function varint(number) {
    const bytes = [];
    for (; number > 127; number = Math.floor(number / 128)) bytes.push(number % 128 + 128);
    return [...bytes, number];
}
const message = (field, content) => [...varint(field * 8 + 2), ...varint(content.length), ...content];
const text = (field, string) => message(field, [...new TextEncoder().encode(string)]);
const zigzag = number => number < 0 ? -2 * number - 1 : 2 * number;

/** A closed ring through the points, in cells of GRID, as vector tile commands; pen: where the last one ended. */
function ringCommands(points, pen) {
    const steps = points.map(([x, y]) => {
        const to = [x * EXTENT / 64, y * EXTENT / 64];
        const step = [zigzag(to[0] - pen[0]), zigzag(to[1] - pen[1])];
        [pen[0], pen[1]] = to;
        return step;
    });
    return [9, ...steps[0], (points.length - 1) * 8 + 2, ...steps.slice(1).flat(), 15];
}

/** areas: { kind, rings } with the class of the water and rings of points in cells. */
function tileOf(areas, layer = 'water') {
    const features = areas.map(({ rings }, index) => {
        const pen = [0, 0];
        const geometry = rings.flatMap(ring => ringCommands(ring, pen)).flatMap(varint);
        return message(2, [...varint(8), 1, ...message(2, [0, index]), ...varint(24), 3, ...message(4, geometry)]);
    });
    const content = [...text(1, layer), ...features.flat(), ...text(3, 'class'),
        ...areas.flatMap(({ kind }) => message(4, text(1, kind))), ...varint(40), ...varint(EXTENT)];
    return { ...TILE, bytes: new Uint8Array(message(3, content)) };
}

const square = (left, top, size) =>
    [[left, top], [left + size, top], [left + size, top + size], [left, top + size]];

function isWater(mask, column, row) {
    return mask[row * GRID.width + column] > 0;
}

test('the sea is water, its islands and the land beside it are not', () => {
    const mask = waterMask(GRID, [tileOf([{ kind: 'ocean', rings: [square(10, 10, 30), square(20, 20, 5)] }])]);
    assert.ok(isWater(mask, 12, 12));
    assert.ok(!isWater(mask, 22, 22));
    assert.ok(!isWater(mask, 5, 12));
    assert.equal(mask.filter(cell => cell > 0).length, 30 * 30 - 5 * 5);
});

test('large lakes are water, small ones and rivers are not', () => {
    const mask = waterMask(GRID, [tileOf([
        { kind: 'lake', rings: [square(2, 2, 10)] },
        { kind: 'lake', rings: [square(20, 2, 5)] },
        { kind: 'river', rings: [square(40, 2, 10)] },
    ])]);
    assert.ok(isWater(mask, 5, 5));
    assert.ok(!isWater(mask, 22, 4));
    assert.ok(!isWater(mask, 45, 5));
});

test('a lake cut in two by the tiles is measured whole', () => {
    const mask = waterMask(GRID, [
        tileOf([{ kind: 'lake', rings: [square(2, 2, 6)] }]), tileOf([{ kind: 'lake', rings: [square(8, 2, 6)] }]),
    ]);
    assert.ok(isWater(mask, 4, 4));
    assert.ok(isWater(mask, 10, 4));
});

test('water reaching beyond the grid ends at its edge', () => {
    const mask = waterMask(GRID, [tileOf([{ kind: 'ocean', rings: [square(-2, -2, 68)] }])]);
    assert.ok(mask.every(cell => cell > 0));
});

test('a tile without water leaves the grid dry', () => {
    const elsewhere = tileOf([{ kind: 'ocean', rings: [square(0, 0, 64)] }], 'landuse');
    const mask = waterMask(GRID, [elsewhere, { ...TILE, bytes: new Uint8Array() }]);
    assert.ok(mask.every(cell => cell === 0));
});

test('asks for every tile the grid touches', () => {
    const grid = { ...GRID, left: GRID.left + GRID.cell * 32, height: 32 };
    assert.deepEqual(waterTilesOver(grid), [[6, 34, 20], [6, 35, 20]]);
});
