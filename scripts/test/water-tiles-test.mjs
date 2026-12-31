// Checks scripts/lib/water-tiles.mjs (#371), the water under the landscape, on tiles made here.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { waterMask, waterTilesOver } from '../lib/water-tiles.mjs';
import { square, vectorTile } from './mvt-fixture.mjs';

const TILE = { z: 6, x: 34, y: 20 };
// 64 x 64 cells of 1 km over the tile
const GRID = { left: TILE.x / 64, top: TILE.y / 64, cell: 1 / 64 / 64, width: 64, height: 64, cellKm: 1 };

/** areas: { kind, rings } with the class of the water and rings of points in cells of GRID. */
const tileOf = (areas, layer) => ({ ...TILE, bytes: vectorTile(areas, layer) });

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

test('large water is water, small water and rivers are not', () => {
    const water = tileOf([
        { kind: 'lake', rings: [square(2, 2, 10)] },
        { kind: 'lake', rings: [square(20, 2, 5)] },
        // Nothing tells it from a lake: a corner of the sea that the grid cuts off
        { kind: 'ocean', rings: [square(20, 20, 5)] },
    ]);
    const rivers = vectorTile([{ kind: 'river', rings: [square(40, 2, 10)] }], 'river_pond');
    const mask = waterMask(GRID, [{ ...TILE, bytes: Buffer.concat([water.bytes, rivers]) }]);
    assert.ok(isWater(mask, 5, 5));
    assert.ok(!isWater(mask, 22, 4));
    assert.ok(!isWater(mask, 22, 22));
    assert.ok(!isWater(mask, 45, 5));
});

test('a lake cut in two by the tiles is measured whole', () => {
    const mask = waterMask(GRID, [
        tileOf([{ kind: 'lake', rings: [square(2, 2, 6)] }]), tileOf([{ kind: 'lake', rings: [square(8, 2, 6)] }]),
    ]);
    assert.ok(isWater(mask, 4, 4));
    assert.ok(isWater(mask, 10, 4));
});

test('water at the two ends of a row is not one', () => {
    const mask = waterMask(GRID, [tileOf([
        { kind: 'lake', rings: [square(0, 2, 6)] },
        { kind: 'lake', rings: [square(58, 1, 6)] },
    ])]);
    assert.ok(!isWater(mask, 2, 4));
    assert.ok(!isWater(mask, 60, 4));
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
