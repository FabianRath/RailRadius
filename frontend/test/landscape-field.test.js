import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
    LEVELS, TILE_SIZE, elevationTile, heightScale, nearestStation, reliefTile,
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
    const pixels = reliefTile(FIELD, colours, heightScale([station('Hub', 0, 0, 1000)]), 0, 0, 0);
    const centre = TILE_SIZE / 2 * TILE_SIZE + TILE_SIZE / 2;

    assert.equal(pixels[0], 0);
    // The flat summit lies on a contour's level, so it is inked: 240 darkened
    assert.ok(pixels[4 * centre] > 150, `${pixels[4 * centre]}`);
});

// A hill in the middle of the world, flat towards the edges, its samples `size` to a side
const hill = size => ({
    left: 0, top: 0, cell: 1 / size, width: size, height: size, cellKm: 1000, unit: 1 / 4095,
    heights: Uint16Array.from({ length: size * size }, (_, i) => {
        const away = Math.hypot(i % size / size - 0.5, Math.floor(i / size) / size - 0.5);
        return Math.round(4095 * Math.exp(-((away / 0.12) ** 2)));
    }),
});

test('the light falls from the north-west', () => {
    const grey = LEVELS.map(() => [150, 150, 150]);
    // Levels out of reach, so that no contour darkens a pixel
    const tile = reliefTile({ ...hill(32), cellKm: 10 }, grey, trains => trains === 0 ? 0 : 2, 0, 0, 0);
    const at = (x, y) => tile[4 * (y * TILE_SIZE + x)];

    assert.ok(at(108, 108) > 150, `${at(108, 108)} facing the light`);
    assert.ok(at(148, 148) < 150, `${at(148, 148)} facing away`);
});

test('off the grid the relief is the land\'s colour, without an edge', () => {
    const colours = LEVELS.map((_, index) => [index * 40, 200 - index * 20, 100]);
    // The grid covers one quarter of the world, and these tiles lie beside it and across its border
    const field = { ...hill(32), cell: 1 / 64 };
    const heightOf = heightScale([station('Hub', 0, 0, 1000)]);
    const beside = reliefTile(field, colours, heightOf, 1, 1, 1);
    const across = reliefTile(field, colours, heightOf, 0, 0, 0);

    assert.deepEqual(new Set(beside.filter((_, i) => i % 4 === 0)), new Set([0]));
    assert.deepEqual([...across.slice(-4)], [0, 200, 100, 255]);
    assert.deepEqual([...across.slice(4 * 130, 4 * 131)], [0, 200, 100, 255]);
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
