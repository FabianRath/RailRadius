// The server builds the landscape's terrain too (#464), in LandscapeField.java. This recording is what the page's
// functions make of its input; LandscapeFieldTest holds Java to the same numbers.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';
import { flattenWater, heightField, mercatorX, thinned, withAloneKm } from '../js/landscape-field.js';

const RECORDING = new URL('../../backend/src/test/resources/landscape-parity.json', import.meta.url);
const TOLERANCE = 1e-6;

test('the terrain of the recording is what the server is held to', async () => {
    const recording = JSON.parse(await readFile(RECORDING, 'utf8'));
    const stations = recording.stations.map(([id, longitude, latitude, trainsPerDay]) =>
        ({ id, longitude, latitude, trainsPerDay }));
    const [bentTrains, bent] = recording.bent;
    const field = heightField(stations,
        [...recording.stretches, [bentTrains, bent]].map(([trainsPerDay, points]) => ({ trainsPerDay, points })));
    const coast = (mercatorX(recording.coastLongitude) - field.left) / field.cell;
    flattenWater(field, Uint8Array.from(field.heights, (_, i) => i % field.width >= coast ? 1 : 0), stations);
    const { heights, ...grid } = field;

    assert.deepEqual(grid, recording.grid);
    recording.samples.forEach((height, i) =>
        assert.ok(Math.abs(heights[i * recording.sampleEvery] - height) <= TOLERANCE, `sample ${i}`));
    assert.ok(Math.abs(heights.reduce((sum, height) => sum + height, 0) - recording.sum) <= 0.01);
    assert.deepEqual(withAloneKm(stations).map(({ id, aloneKm }) => [id, aloneKm]), recording.named);
    assert.deepEqual(thinned(bent, grid.cellKm), recording.thinned);
});
