import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
    LEVELS, TILE_SIZE, elevationTile, heightScale, nearestStation, reliefPixels,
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

test('finds the station nearest to a place, within a limit', () => {
    const place = { longitude: 14.4, latitude: 48.3 };
    assert.equal(nearestStation([VIENNA, LINZ, GRAZ], place, 20), LINZ);
    assert.equal(nearestStation([VIENNA, LINZ, GRAZ], place, 5), null);
});
