import assert from 'node:assert/strict';
import test from 'node:test';

import { blockOfCell, blockOfNumber, cellFile, cellOfBlock, cellsInView, gridOf, hubsOf } from '../js/label-grid.js';

const hubs = { bounds: [8, 47, 17, 50], names: 'Wien Hbf\nQuito', countries: 'ATZZ', importance: [14, 12],
    latitudes: [48.185, 0], longitudes: [16.3747, -78.5] };

test('the cells of a view lie in the grid, also where the map shows the world beside itself', () => {
    const grid = gridOf([8, 47, 17, 50]);

    assert.deepEqual(grid, { left: 2, low: 18, across: 3, up: 3 });
    assert.deepEqual(cellsInView(grid, [[12.5, 47.6], [13, 48]]), [4]);
    assert.deepEqual(cellsInView(grid, [[372.5, 47.6], [373, 48]]), [4]);
    assert.deepEqual(cellsInView(grid, [[-40, 0], [-30, 10]]), []);
});

test('a cell block names its file, and a number its block', () => {
    assert.deepEqual(cellOfBlock(blockOfCell(4, 1)), { cell: 4, half: 1 });
    assert.equal(cellFile(blockOfCell(4, 1)), '4-10.bin');
    // Blocks 1 and 2 hold nothing
    assert.equal(blockOfNumber([0, 2, 2, 2, 5], 2), 3);
});

test('the hubs are read by number, without a country where there is none', () => {
    const stations = hubsOf(hubs);

    assert.deepEqual(stations.map(({ number, name, country }) => [number, name, country]),
        [[0, 'Wien Hbf', 'AT'], [1, 'Quito', null]]);
});

// Israel, Morocco, Brazil and Costa Rica: an empty text split into one empty name, and every name after it was garbled
test('a region without a hub has no hubs, not a nameless one', () => {
    assert.deepEqual(hubsOf({ bounds: [34, 29, 36, 34], names: '', countries: '', importance: [], latitudes: [],
        longitudes: [] }), []);
});

test('a hubs file whose columns do not fit is refused', () => {
    assert.throws(() => hubsOf({ ...hubs, countries: 'AT' }), /damaged/);
    assert.throws(() => hubsOf({ ...hubs, latitudes: [48.185] }), /damaged/);
    assert.throws(() => hubsOf({ ...hubs, bounds: undefined }), /damaged/);
});
