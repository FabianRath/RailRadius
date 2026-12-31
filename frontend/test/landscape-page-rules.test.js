import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';
import { elevationTile, reliefPixels } from '../js/landscape-field.js';
import { decodeHeights, parseLandscape, reliefBounds, stationLabel, trainsText } from '../js/landscape-page-rules.js';
import { setLanguage } from '../js/i18n.js';

// The server's test writes exactly this file (LandscapeFileTest)
const SAMPLE = '../../backend/src/test/resources/landscape-heights-sample.json';

// Web Mercator from 0 to 1 over the world, as the grid lies
const mercatorX = longitude => (longitude + 180) / 360;
const mercatorY = latitude => 0.5 - Math.log(Math.tan(Math.PI / 4 + latitude * Math.PI / 360)) / (2 * Math.PI);

async function sample() {
    const recording = JSON.parse(await readFile(new URL(SAMPLE, import.meta.url), 'utf8'));
    return { ...recording, field: decodeHeights(new Uint8Array(Buffer.from(recording.file, 'base64')).buffer) };
}

test('the server\'s heights are decoded, with the grid they lie on', async () => {
    const { field, grid, busiest, steps } = await sample();
    const { heights, unit, ...decoded } = field;

    assert.deepEqual(decoded, { ...grid, busiest });
    assert.deepEqual([...heights], steps);
    assert.equal(unit, 1 / 4095);
});

test('a file of another format is refused', () => {
    assert.throws(() => decodeHeights(new ArrayBuffer(56)), /Unknown format/);
});

test('heights held in steps read as the heights they are', async () => {
    const { field } = await sample();
    const floats = { ...field, unit: 1, heights: Float32Array.from(field.heights, q => q * field.unit) };

    const colours = Array.from({ length: 7 }, (_, level) => [level * 30, 100, 200 - level * 20]);
    const heightOf = trains => Math.sqrt(trains / field.busiest);
    assert.deepEqual(reliefPixels(field, colours, heightOf, 0, 3), reliefPixels(floats, colours, heightOf, 0, 3));
    assert.deepEqual(elevationTile(field, 0, 0, 0), elevationTile(floats, 0, 0, 0));
});

test('a relief painted in parts is the relief painted at once', async () => {
    const { field } = await sample();
    const colours = Array.from({ length: 7 }, (_, level) => [level * 30, 100, 200 - level * 20]);
    const heightOf = trains => Math.sqrt(trains / field.busiest);
    const parts = [reliefPixels(field, colours, heightOf, 0, 2), reliefPixels(field, colours, heightOf, 2, 1)];

    assert.deepEqual(Uint8ClampedArray.from([...parts[0], ...parts[1]]), reliefPixels(field, colours, heightOf, 0, 3));
});

test('the picture starts half a cell before the first sample, so both sizes lie alike', () => {
    const fine = { left: 0.5, top: 0.3, cell: 0.001, width: 8, height: 4 };
    const coarse = { ...fine, cell: 0.004, width: 2, height: 1 };

    for (const grid of [fine, coarse]) {
        const [[west, south], [east, north]] = reliefBounds(grid);
        const close = (actual, expected) => assert.ok(Math.abs(actual - expected) < 1e-12, `${actual} ${expected}`);
        close(mercatorX(west), grid.left - grid.cell / 2);
        close(mercatorX(east), grid.left - grid.cell / 2 + grid.width * grid.cell);
        close(mercatorY(north), grid.top - grid.cell / 2);
        close(mercatorY(south), grid.top - grid.cell / 2 + grid.height * grid.cell);
    }
});

test('the stations file becomes stations and tracks of places', () => {
    const { stations, stretches } = parseLandscape({
        stations: [['a:1', 'Wien', 16.4, 48.2, 400.5, 999]], stretches: [[12, [16.4, 48.2, 16.5, 48.3]]],
    });

    assert.deepEqual(stations,
        [{ id: 'a:1', name: 'Wien', longitude: 16.4, latitude: 48.2, trainsPerDay: 400.5, aloneKm: 999 }]);
    assert.deepEqual(stretches, [{ trainsPerDay: 12, points: [[16.4, 48.2], [16.5, 48.3]] }]);
});

test('a station is named with its trains a day, in the page\'s language', () => {
    const station = { name: 'Wien', longitude: 16.4, latitude: 48.2, trainsPerDay: 1161.6 };

    assert.deepEqual(stationLabel(station), { longitude: 16.4, latitude: 48.2, text: 'Wien: 1,162 trains a day' });
    assert.equal(trainsText(1.2), '1 train a day');
    assert.equal(trainsText(0.4), 'less than one train a day');
    setLanguage('de');
    assert.equal(trainsText(2000), '2.000 Züge am Tag');
    setLanguage('en');
});
