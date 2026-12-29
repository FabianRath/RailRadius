import { test } from 'node:test';
import assert from 'node:assert/strict';
import { formatLink, parseLink } from '../js/deep-link.js';
import { defaultQuery } from '../js/query.js';

const STATION = 'austria:1290401';

test('a link at the defaults holds only the station and the changes', () => {
    assert.equal(formatLink(STATION, defaultQuery()), 'from=austria:1290401&transfers=1');
});

test('a link holds the values that differ from the defaults', () => {
    const query = { ...defaultQuery(), maxTransfers: 3, maxJourneyHours: 2.5, minWaitMinutes: 10 };
    assert.equal(formatLink(STATION, query), 'from=austria:1290401&transfers=3&hours=2.5&minwait=10');
});

test('the wait limit switched off is written as the whole wait range (B56)', () => {
    const query = { ...defaultQuery(), waitLimited: false, minWaitMinutes: 10, maxWaitMinutes: 60 };
    assert.equal(formatLink(STATION, query), 'from=austria:1290401&transfers=1&minwait=0&maxwait=360');
});

test('a link names the theoretical network, and leaves the live one out (#280)', () => {
    assert.equal(formatLink(STATION, { ...defaultQuery(), mode: 'theoretical' }),
        'from=austria:1290401&transfers=1&mode=theoretical');
    assert.equal(parseLink('?from=austria:1290401&mode=theoretical').query.mode, 'theoretical');
    assert.equal(parseLink('?from=austria:1290401&mode=live').query.mode, 'live');
    assert.equal(parseLink('?from=austria:1290401&mode=other').query.mode, 'live');
});

test('a link to the network reach names its mode but no waits or journey hours, which it ignores (#281)', () => {
    const query = { ...defaultQuery(), maxJourneyHours: 3, waitLimited: false, mode: 'network' };
    assert.equal(formatLink(STATION, query), 'from=austria:1290401&transfers=1&mode=network');
    assert.equal(parseLink('?from=austria:1290401&mode=network').query.mode, 'network');
});

test('a link names the whole timetable, and leaves the 4 weeks out (#274)', () => {
    assert.equal(formatLink(STATION, { ...defaultQuery(), horizon: 'all' }),
        'from=austria:1290401&transfers=1&horizon=all');
    assert.equal(parseLink('?from=austria:1290401&horizon=all').query.horizon, 'all');
    assert.equal(parseLink('?from=austria:1290401&horizon=4w').query.horizon, '4w');
    assert.equal(parseLink('?from=austria:1290401&horizon=1y').query.horizon, '4w');
});

test('a link to the network reach leaves the horizon out, as it has no days (#274, #281)', () => {
    assert.equal(formatLink(STATION, { ...defaultQuery(), mode: 'network', horizon: 'all' }),
        'from=austria:1290401&transfers=1&mode=network');
});

test('a link without a start station is no search', () => {
    assert.equal(parseLink('?transfers=2'), null);
});

test('a link with only the station opens the default query', () => {
    assert.deepEqual(parseLink('?from=austria:1290401'), { stationId: STATION, query: defaultQuery() });
});

test('a link with the whole wait range opens with the limit off (B56)', () => {
    const { query } = parseLink('?from=austria:1290401&transfers=2&minwait=0&maxwait=360');
    assert.deepEqual(query, { ...defaultQuery(), maxTransfers: 2, waitLimited: false });
});

test('linked values are clamped, and ones that are no number keep the default', () => {
    const { query } = parseLink('?from=austria:1290401&transfers=19&hours=abc&minwait=-5&maxwait=120');
    assert.deepEqual(query, { ...defaultQuery(), maxTransfers: 10, minWaitMinutes: 0, maxWaitMinutes: 120 });
});

test('a query survives the round trip through a link', () => {
    const queries = [
        defaultQuery(),
        { ...defaultQuery(), waitLimited: false },
        { ...defaultQuery(), mode: 'theoretical' },
        { ...defaultQuery(), mode: 'network' },
        { ...defaultQuery(), horizon: 'all' },
        { maxTransfers: 0, maxJourneyHours: 24, waitLimited: true, minWaitMinutes: 200, maxWaitMinutes: 100,
            mode: 'live', horizon: '4w' },
        { maxTransfers: 3, maxJourneyHours: 4.5, waitLimited: true, minWaitMinutes: 0, maxWaitMinutes: 90,
            mode: 'live', horizon: '4w' }
    ];
    queries.forEach(query => {
        assert.deepEqual(parseLink(`?${formatLink(STATION, query)}`), { stationId: STATION, query });
    });
});
