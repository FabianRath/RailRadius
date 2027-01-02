import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
    BASE_SOURCE, baseLayers, exaggerationAt, HEIGHT_SOURCE, isFromAbove, landscapeStyle, nextView, RELIEF_SOURCE,
    stationData, tileOf, trackData, WATER_LAYERS,
} from '../js/landscape-style.js';

test('the mountains grow as the map zooms out, up to a limit', () => {
    assert.equal(exaggerationAt(1, 8), exaggerationAt(1, 7));
    assert.ok(exaggerationAt(1, 5.2) > 1.99 * exaggerationAt(1, 7));
    assert.equal(exaggerationAt(1, 2), exaggerationAt(1, 0));
});

test('the height slider scales the mountains down to flat', () => {
    assert.equal(exaggerationAt(2, 7), 2 * exaggerationAt(1, 7));
    assert.equal(exaggerationAt(0, 7), 0);
});

const OPENING = { pitch: 55, bearing: -12 };
const ABOVE = { pitch: 0, bearing: 0 };

test('a press on a tilted or turned view looks from above with north up, and the next goes back', () => {
    for (const view of [{ pitch: 70, bearing: 40 }, { pitch: 0, bearing: 90 }, { pitch: 30, bearing: 0 }]) {
        const first = nextView(view, null, OPENING);
        assert.deepEqual(first.to, ABOVE);
        assert.deepEqual(nextView(first.to, first.before, OPENING).to, view);
    }
});

test('a view from above without one from before tilts to the opening view', () => {
    assert.deepEqual(nextView(ABOVE, null, OPENING).to, OPENING);
    assert.ok(isFromAbove({ pitch: 0.2, bearing: -0.3 }));
    assert.ok(!isFromAbove({ pitch: 0, bearing: 5 }));
});

test('a tile\'s URL says which tile it is, of the relief or of the heights', () => {
    const { sources } = landscapeStyle({ colours: {} });
    const urlOf = source => sources[source].tiles[0].replace('{z}/{x}/{y}', '7/68/44');

    assert.deepEqual(tileOf(urlOf(RELIEF_SOURCE)), { relief: true, z: 7, x: 68, y: 44 });
    assert.deepEqual(tileOf(urlOf(HEIGHT_SOURCE)), { relief: false, z: 7, x: 68, y: 44 });
});

test('every layer has its source', () => {
    const style = landscapeStyle({ colours: {} });
    for (const { source } of style.layers.filter(layer => layer.source)) assert.ok(style.sources[source], source);
});

test('the base map joins under the tracks and names, its borders those on land', () => {
    const ids = landscapeStyle({ colours: {} }).layers.map(({ id }) => id);
    const layers = baseLayers({ water: 'blue', border: 'grey' });

    assert.deepEqual(layers.map(([{ id }, under]) => [id, under]),
        [['water', 'tracks'], ['river_pond', 'tracks'], ['borders', 'names']]);
    for (const [layer, under] of layers) {
        assert.equal(layer.source, BASE_SOURCE);
        assert.ok(ids.includes(under), under);
        assert.equal(layer.filter, undefined);
    }
    assert.equal(layers.at(-1)[0]['source-layer'], 'country');
    assert.deepEqual(layers.slice(0, 2).map(([{ id }]) => id), WATER_LAYERS);
});

test('tracks and stations stand as high as their trains say', () => {
    const heightOf = trainsPerDay => trainsPerDay / 400;
    const [track] = trackData([{ trainsPerDay: 100, points: [[16.4, 48.2], [16.5, 48.3]] }], heightOf).features;
    const [station] = stationData(
        [{ name: 'Wien', longitude: 16.4, latitude: 48.2, trainsPerDay: 400, aloneKm: 999 }], heightOf).features;

    assert.equal(track.properties.height, 0.25);
    assert.deepEqual(station.properties, { name: 'Wien', height: 1, aloneKm: 999 });
});
