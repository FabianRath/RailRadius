import assert from 'node:assert/strict';
import { test } from 'node:test';
import { exaggerationAt, heightTileOf, landscapeStyle } from '../js/landscape-style.js';

test('the mountains grow as the map zooms out, up to a limit', () => {
    assert.equal(exaggerationAt(1, 8), exaggerationAt(1, 7));
    assert.ok(exaggerationAt(1, 5.2) > 1.99 * exaggerationAt(1, 7));
    assert.equal(exaggerationAt(1, 2), exaggerationAt(1, 0));
});

test('the height slider scales the mountains down to flat', () => {
    assert.equal(exaggerationAt(2, 7), 2 * exaggerationAt(1, 7));
    assert.equal(exaggerationAt(0, 7), 0);
});

test('reads the tile out of its URL', () => {
    assert.deepEqual(heightTileOf('landscape://7/68/44'), [7, 68, 44]);
});

test('every layer has its source and the relief covers the bounds', () => {
    const style = landscapeStyle({
        stations: [{ name: 'Wien', longitude: 16.4, latitude: 48.2, trainsPerDay: 400, aloneKm: 999 }],
        stretches: [{ trainsPerDay: 100, onTrack: true, points: [[16.4, 48.2], [16.5, 48.3]] }],
        bounds: [[9, 46], [17, 49]], relief: null, colours: {},
    });
    for (const { source } of style.layers.filter(layer => layer.source)) assert.ok(style.sources[source], source);
    assert.deepEqual(style.sources.relief.coordinates, [[9, 49], [17, 49], [17, 46], [9, 46]]);
    assert.equal(style.sources.tracks.data.features[0].properties.height, 0.5);
});
