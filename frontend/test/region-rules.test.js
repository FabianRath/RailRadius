import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
    centreOf, regionAt, regionsOf, regionToLoad, staleVersionKeys, versionKey
} from '../js/region-rules.js';

const EUROPE = { region: 'europe', version: 'e1', path: '/api/browser-data/e1.bin', bounds: [-9.5, 36.0, 31.6, 71.2] };
const AMERICA = { region: 'north-america', version: 'a1', path: '/api/browser-data/a1.bin',
    bounds: [-124.2, 25.8, -66.9, 49.4] };
// Inside Europe's box
const SWITZERLAND = { region: 'switzerland', version: 's1', path: '/api/browser-data/s1.bin',
    bounds: [5.9, 45.8, 10.5, 47.8] };
const SERVER = { version: 'e1', path: '/api/browser-data/e1.bin', regions: [EUROPE, AMERICA] };

test('each region has its own key', () => {
    assert.equal(versionKey('north-america'), 'railradius.browserDataVersion.north-america');
});

test('the key from before regions and those of regions the server no longer lists are stale', () => {
    const keys = ['railradius.browserDataVersion', 'railradius.browserDataVersion.europe',
        'railradius.browserDataVersion.oceania', 'railradius.theme', 'railradius.browserDataVersionX'];

    assert.deepEqual(staleVersionKeys(keys, [EUROPE, AMERICA]),
        ['railradius.browserDataVersion', 'railradius.browserDataVersion.oceania']);
});

test('a point lies in the region whose bounds hold it', () => {
    assert.equal(regionAt([EUROPE, AMERICA], 40.75, -73.99), AMERICA);
    assert.equal(regionAt([EUROPE, AMERICA], 48.21, 16.37), EUROPE);
});

test('of two regions holding a point, the smaller one counts', () => {
    assert.equal(regionAt([EUROPE, SWITZERLAND], 46.95, 7.44), SWITZERLAND);
    assert.equal(regionAt([SWITZERLAND, EUROPE], 46.95, 7.44), SWITZERLAND);
});

test('a point on a region\'s edge lies in it: its bounds are its outermost stations', () => {
    assert.equal(regionAt([AMERICA], 25.8, -66.9), AMERICA);
});

test('a point in no region, or without coordinates, has none', () => {
    assert.equal(regionAt([EUROPE, AMERICA], -33.87, 151.21), null);
    assert.equal(regionAt([EUROPE, AMERICA], null, null), null);
    assert.equal(regionAt([{ ...EUROPE, bounds: null }], 48.21, 16.37), null);
});

test('the centre of a view', () => {
    assert.deepEqual(centreOf([[9.5, 46.4], [17.5, 49.0]]), { latitude: 47.7, longitude: 13.5 });
    assert.equal(centreOf(null), null);
});

test('a place loads its own region, else the one the top-level fields describe', () => {
    assert.equal(regionToLoad(SERVER, { latitude: 40.75, longitude: -73.99 }), AMERICA);
    assert.equal(regionToLoad(SERVER, { latitude: -33.87, longitude: 151.21 }), EUROPE);
    assert.equal(regionToLoad({ ...SERVER, regions: [AMERICA, EUROPE] }, null), EUROPE);
});

test('a server from before regions has one region: its top-level file', () => {
    const server = { version: 'v1', path: '/api/browser-data/v1.bin', sizeBytes: 10 };

    assert.deepEqual(regionsOf(server),
        [{ region: 'europe', version: 'v1', path: '/api/browser-data/v1.bin', sizeBytes: 10, bounds: null }]);
    assert.equal(regionToLoad(server, { latitude: 40.75, longitude: -73.99 }).version, 'v1');
});
