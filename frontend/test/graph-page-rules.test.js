import assert from 'node:assert/strict';
import { test } from 'node:test';

import {
    addressOfStation, bestLinked, clampLinksAway, countriesShown, countryColours, DEFAULT_LINKS_AWAY, MAX_LINKS_AWAY,
    linkedIndex, parseGraph, pinchedView, stationOfAddress,
} from '../js/graph-page-rules.js';

/** A graph of stations named after their countries, as /api/graph answers it. */
function graphOf(countries, links) {
    return parseGraph({ stations: countries.map((country, i) => [`feed:${i}`, `Station ${i}`, country]), links });
}

test('the answer of /api/graph gives stations, links, degrees and neighbours', () => {
    const network = graphOf(['AT', null, 'HU'], [0, 1, 1, 2]);

    assert.deepEqual(network.stations[1], { id: 'feed:1', name: 'Station 1', country: null });
    assert.equal(network.indexOfId.get('feed:2'), 2);
    assert.deepEqual([...network.degrees], [1, 2, 1]);
    assert.deepEqual([...network.adjacency.neighbours.subarray(1, 3)].sort(), [0, 2]);
});

test('the links away stay within 1 and the limit', () => {
    assert.equal(clampLinksAway(0), 1);
    assert.equal(clampLinksAway('2.4'), 2);
    assert.equal(clampLinksAway(1000), MAX_LINKS_AWAY);
    assert.equal(clampLinksAway('x'), DEFAULT_LINKS_AWAY);
});

test('the best-linked station is the one with the most links', () => {
    assert.equal(bestLinked(graphOf(['AT', 'AT', 'AT'], [0, 1, 1, 2]).degrees), 1);
});

test('an address holds the station, with its colons as they are', () => {
    const address = addressOfStation('/graph', 'austria:at:1');

    assert.equal(address, '/graph?from=austria:at:1');
    assert.equal(stationOfAddress(address.slice(address.indexOf('?'))), 'austria:at:1');
    assert.equal(stationOfAddress(''), null);
    assert.equal(stationOfAddress('?from='), null);
});

test('countries with links between them get different colours, and two apart too while colours last', () => {
    // A ring of five countries, each linked to the next
    const network = graphOf(['A', 'B', 'C', 'D', 'E'], [0, 1, 1, 2, 2, 3, 3, 4, 4, 0]);

    const colourOf = countryColours(network, 7);

    assert.equal(new Set(colourOf.values()).size, 5);
});

test('with few colours, linked countries still differ', () => {
    const network = graphOf(['A', 'B', 'C', 'D'], [0, 1, 1, 2, 2, 3]);

    const colourOf = countryColours(network, 2);

    for (const [from, to] of [['A', 'B'], ['B', 'C'], ['C', 'D']]) assert.notEqual(colourOf.get(from), colourOf.get(to));
});

test('a station without a country gets no colour of a country', () => {
    assert.deepEqual([...countryColours(graphOf(['AT', null], [0, 1]), 7).keys()], ['AT']);
});

test('the legend lists the countries of the shown stations, most stations first', () => {
    const { stations } = graphOf(['AT', 'HU', 'HU', null, 'SK'], []);
    const colourOf = new Map([['AT', 0], ['HU', 1], ['SK', 2]]);

    assert.deepEqual(countriesShown(stations, [0, 1, 2, 3], colourOf, 7), [
        { country: 'HU', count: 2, colour: 1 },
        { country: 'AT', count: 1, colour: 0 },
        { country: null, count: 1, colour: 7 },
    ]);
});

test('two fingers moving apart zoom around the point between them, which they also drag', () => {
    const view = { scale: 1, offsetX: 0, offsetY: 0, turned: false };
    const before = [{ x: 90, y: 100 }, { x: 110, y: 100 }];
    const after = [{ x: 100, y: 130 }, { x: 140, y: 130 }];

    const pinched = pinchedView(view, before, after, 0.1, 10);

    assert.equal(pinched.scale, 2);
    // The point that was between the fingers, (100, 100) in the layout, is between them still
    assert.equal(100 * pinched.scale + pinched.offsetX, 120);
    assert.equal(100 * pinched.scale + pinched.offsetY, 130);
});

test('a pinch stops at the scale limits', () => {
    const view = { scale: 1, offsetX: 0, offsetY: 0, turned: false };

    const pinched = pinchedView(view, [{ x: 0, y: 0 }, { x: 10, y: 0 }], [{ x: 0, y: 0 }, { x: 1000, y: 0 }], 0.1, 4);

    assert.equal(pinched.scale, 4);
});

test('a linked station is found by its ID, or by the one its feed has since given it', async () => {
    const indexOfId = new Map([['a:new', 3]]);
    const fetchStation = async id => ({ id: id === 'a:old' ? 'a:new' : 'a:elsewhere' });

    assert.equal(await linkedIndex('a:new', indexOfId, () => assert.fail('known already')), 3);
    assert.equal(await linkedIndex('a:old', indexOfId, fetchStation), 3);
    assert.equal(await linkedIndex('a:x', indexOfId, fetchStation), undefined);
    assert.equal(await linkedIndex('a:x', indexOfId, async () => { throw new Error('HTTP 404'); }), undefined);
});
