import { test } from 'node:test';
import assert from 'node:assert/strict';
import { boundsOfCountries } from '../js/country-bounds.js';

test('the first view spans the covered European countries', () => {
    assert.deepEqual(boundsOfCountries(['AT', 'HU']), [[9.5, 45.7], [22.9, 49.0]]);
});

test('a covered country outside Europe leaves the first view on Europe', () => {
    assert.deepEqual(boundsOfCountries(['AT', 'CN', 'HU']), boundsOfCountries(['AT', 'HU']));
});

test('without a European country the first view shows the others', () => {
    assert.deepEqual(boundsOfCountries(['CN']), [[73.5, 18.1], [134.8, 53.6]]);
});

test('unknown codes give no first view', () => {
    assert.equal(boundsOfCountries(['ZZ']), null);
});

test('Vietnam, which has a timetable, gets a first view', () => {
    assert.deepEqual(boundsOfCountries(['VN']), [[103.9, 10.7], [109.3, 22.5]]);
});
