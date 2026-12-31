import assert from 'node:assert/strict';
import { test } from 'node:test';

import { mainStation, startStations } from '../js/city-rules.js';

const NORD = { id: 'france:nord', name: 'Paris Nord' };
const EST = { id: 'france:est', name: 'Paris Est' };

test('a search from a station begins at that one', () => {
    assert.deepEqual(startStations(NORD), [NORD]);
    assert.equal(mainStation(NORD), NORD);
});

test('a search from a city begins at all its stations, and its main one stands for it', () => {
    const paris = { id: 'city:paris', name: 'Paris', cityStations: [NORD, EST] };

    assert.deepEqual(startStations(paris), [NORD, EST]);
    assert.equal(mainStation(paris), NORD);
});
