import assert from 'node:assert/strict';
import { test } from 'node:test';

import { stationMatcher } from '../js/station-field-rules.js';

const NAMES = [['Vienna Meidling', 'Wien Meidling'], ['Wien Hbf', 'Wien Hbf'], ['St. Pölten'], ['Wiener Neustadt']];
const matches = stationMatcher(NAMES, [5, 9, 3, 1]);

test('names starting with the query come before those that only contain it, each by weight', () => {
    assert.deepEqual(matches('wien', 10), [1, 0, 3]);
});

test('a station is found by its own name too, and listed once', () => {
    assert.deepEqual(matches('meidling', 10), [0]);
});

test('accents and case do not count, and the limit holds', () => {
    assert.deepEqual(matches('POLTEN', 10), [2]);
    assert.deepEqual(matches('wien', 1), [1]);
    assert.deepEqual(matches(' ', 10), []);
});
