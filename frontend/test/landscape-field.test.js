import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
    LEVELS, TILE_SIZE, elevationTile, heightScale, nearestStation, reliefPixels, reliefTile,
} from '../js/landscape-field.js';

const station = (name, longitude, latitude, trainsPerDay) => ({ name, longitude, latitude, trainsPerDay });
const VIENNA = station('Vienna', 16.4, 48.2, 400);
const LINZ = station('Linz', 14.3, 48.3, 100);
const GRAZ = station('Graz', 15.4, 47.1, 100);

// The whole world in 64 x 64 cells, flat but for a summit of height 1 on a few cells around its middle
const SIZE = 64;
const FIELD = {
    left: 0, top: 0, cell: 1 / SIZE, width: SIZE, height: SIZE, cellKm: 1, unit: 1 / 4095,
    heights: Uint16Array.from({ length: SIZE * SIZE }, (_, i) =>
        Math.abs(i % SIZE - SIZE / 2) <= 2 && Math.abs(Math.floor(i / SIZE) - SIZE / 2) <= 2 ? 4095 : 0),
};

test('four times the trains are twice the height', () => {
    const heightOf = heightScale([VIENNA, LINZ]);
    assert.equal(heightOf(400), 1);
    assert.equal(heightOf(100), 0.5);
});

test('a height tile holds the elevation in metres', () => {
    const tile = elevationTile(FIELD, 0, 0, 0);
    const metresAt = (x, y) => {
        const pixel = 4 * (y * TILE_SIZE + x);
        return tile[pixel] * 256 + tile[pixel + 1] + tile[pixel + 2] / 256 - 32768;
    };

    assert.equal(metresAt(TILE_SIZE / 2, TILE_SIZE / 2), 20000);
    assert.equal(metresAt(0, 0), 0);
});

test('the relief takes the valley colour on flat land and the summit colour on the highest ground', () => {
    const colours = LEVELS.map((_, index) => [index * 40, 100, 100]);
    const pixels = reliefPixels(FIELD, colours, heightScale([station('Hub', 0, 0, 1000)]), 0, SIZE);
    const centre = SIZE / 2 * SIZE + SIZE / 2;

    assert.equal(pixels[0], 0);
    assert.equal(pixels[4 * centre], 240);
});

// A hill in the middle of the world, flat towards the edges, its samples `size` to a side; pixel p of the zoom-0 tile lies on sample p * size / 256
const hill = size => ({
    left: 0.5 / TILE_SIZE, top: 0.5 / TILE_SIZE, cell: 1 / size, width: size, height: size, cellKm: 1000,
    unit: 1 / 4095, heights: Uint16Array.from({ length: size * size }, (_, i) => {
        const away = Math.hypot(i % size / size - 0.5, Math.floor(i / size) / size - 0.5);
        return Math.round(4095 * Math.exp(-((away / 0.12) ** 2)));
    }),
});
const COLOURS = LEVELS.map((_, index) => [index * 40, 200 - index * 20, 100]);
const HILL_HEIGHTS = heightScale([station('Hub', 0, 0, 1000)]);

test('a relief tile with a pixel per cell has the colours, light and contours of the whole picture', () => {
    const field = hill(TILE_SIZE);
    assert.deepEqual(reliefTile(field, COLOURS, HILL_HEIGHTS, 0, 0, 0),
        reliefPixels(field, COLOURS, HILL_HEIGHTS, 0, TILE_SIZE));
});

// The largest step of any channel between two pixels side by side, from column `from` of `left` to the next one
const largestStep = (left, from, right, to) => Array.from({ length: TILE_SIZE }, (_, row) =>
    Math.max(...[0, 1, 2].map(c =>
        Math.abs(left[4 * (row * TILE_SIZE + from) + c] - right[4 * (row * TILE_SIZE + to) + c]))))
    .reduce((most, step) => Math.max(most, step), 0);

test('a relief tile blends between the cells, and neighbouring tiles meet without a seam', () => {
    // 64 pixels to a cell
    const field = hill(32);
    const colours = LEVELS.map(() => [200, 200, 200]);
    const flatLevels = () => 2;
    const left = reliefTile(field, colours, flatLevels, 3, 2, 3);
    const right = reliefTile(field, colours, flatLevels, 3, 3, 3);
    const within = Math.max(...Array.from({ length: TILE_SIZE - 1 }, (_, x) => largestStep(left, x, left, x + 1)));

    assert.ok(within <= 2, `a step of ${within} within the tile`);
    assert.ok(largestStep(left, TILE_SIZE - 1, right, 0) <= within);
});

test('a contour stays a thin line however near the map is', () => {
    // Rising evenly eastwards, one contour, 64 pixels to a cell
    const size = 16;
    const field = { left: 0, top: 0, cell: 1 / size, width: size, height: size, cellKm: 1e6, unit: 1 / 4095,
        heights: Uint16Array.from({ length: size * size }, (_, i) => (i % size) * 200) };
    const levels = trains => trains === 0 ? 0 : trains === LEVELS[1] ? 1000 / 4095 : 2;
    const tile = reliefTile(field, LEVELS.map(() => [200, 200, 200]), levels, 2, 1, 1);
    const inked = Array.from({ length: TILE_SIZE }, (_, x) => tile[4 * x]).filter(red => red < 199);

    assert.ok(inked.length >= 1 && inked.length <= 3, `${inked.length} pixels inked`);
});

test('finds the station nearest to a place, within a limit', () => {
    const place = { longitude: 14.4, latitude: 48.3 };
    assert.equal(nearestStation([VIENNA, LINZ, GRAZ], place, 20), LINZ);
    assert.equal(nearestStation([VIENNA, LINZ, GRAZ], place, 5), null);
});
