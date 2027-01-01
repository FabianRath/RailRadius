import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
    askBrowserData, downloadFeed, fetchBrowserData, fetchCoverage, fetchNetworkGraph, fetchTiles,
    fetchNameFiles, fetchNameJson, fetchStationLabels, fetchTimetableEnd, hasGraphLayout, searchStations,
} from '../js/api.js';

function answerWith(context, response) {
    return context.mock.method(globalThis, 'fetch', async () => response);
}

test('a set of tiles is null while there is none and when it cannot be had', async context => {
    context.mock.method(console, 'warn', () => {});
    const fetch = answerWith(context, new Response(null, { status: 204 }));
    assert.equal(await fetchTiles('rail'), null);
    fetch.mock.mockImplementation(async () => new Response(null, { status: 500 }));
    assert.equal(await fetchTiles('rail'), null);
    fetch.mock.mockImplementation(async () => Response.json({ tiles: [] }));
    assert.deepEqual(await fetchTiles('base'), { tiles: [] });
    assert.equal(fetch.mock.calls.at(-1).arguments[0], '/tiles/base/tiles.json');
});

test('the station labels of a region are asked for by name, of all regions without one', async context => {
    const fetch = answerWith(context, Response.json([]));
    assert.deepEqual(await fetchStationLabels(), []);
    fetch.mock.mockImplementation(async () => Response.json([]));
    await fetchStationLabels('europe');
    assert.equal(fetch.mock.calls[1].arguments[0], '/api/station-labels?region=europe');
});

test('the names files\' version is their folder, and none while the server builds them', async context => {
    const fetch = answerWith(context, Response.json({ names: '/tiles/names/0123456789abcdef/' }));
    assert.equal(await fetchNameFiles(), '0123456789abcdef');
    fetch.mock.mockImplementation(async () => new Response(null, { status: 204 }));
    assert.equal(await fetchNameFiles(), null);
    fetch.mock.mockImplementation(async () => new Response(null, { status: 410 }));
    await assert.rejects(fetchNameJson('/gone'), { status: 410 });
});

test('the graph comes with the version of its ETag, and HEAD tells whether there is a layout', async context => {
    const headers = { ETag: 'W/"0123456789abcdef-gz"' };
    const fetch = answerWith(context, Response.json({ stations: [], links: [] }, { headers }));
    assert.deepEqual(await fetchNetworkGraph(), { stations: [], links: [], version: '0123456789abcdef' });
    fetch.mock.mockImplementation(async () => new Response(null, { status: 404 }));
    assert.equal(await hasGraphLayout(), false);
    fetch.mock.mockImplementation(async () => new Response(null));
    assert.equal(await hasGraphLayout(), true);
    assert.equal(fetch.mock.calls[2].arguments[1].method, 'HEAD');
});

test('a download refused as busy gives the reason, any other failure is an error', async context => {
    const busy = { outcome: 'BUSY', message: 'A GTFS reload is running' };
    const fetch = answerWith(context, Response.json(busy, { status: 409 }));
    assert.deepEqual(await downloadFeed('alpha'), busy);
    fetch.mock.mockImplementation(async () => new Response(null, { status: 500 }));
    await assert.rejects(downloadFeed('alpha'), /HTTP 500/);
});

test('the live network names no mode in its requests', async context => {
    const fetch = context.mock.method(globalThis, 'fetch', async () => Response.json([]));
    await searchStations('wien hbf');
    await searchStations('wien', 'network');
    assert.deepEqual(fetch.mock.calls.map(call => call.arguments[0]),
        ['/api/stations/search?q=wien%20hbf&limit=50', '/api/stations/search?q=wien&limit=50&mode=network']);
});

test('the countries asked for are those of the mode', async context => {
    const fetch = context.mock.method(globalThis, 'fetch', async () => Response.json({ countries: [] }));
    await fetchCoverage();
    await fetchCoverage('network');
    assert.deepEqual(fetch.mock.calls.map(call => call.arguments[0]),
        ['/api/coverage', '/api/coverage?mode=network']);
});

test('a timetable\'s end is asked for the station in the searched mode', async context => {
    const fetch = context.mock.method(globalThis, 'fetch', async () => Response.json({ lastDay: null, country: null }));
    await fetchTimetableEnd('alpha:A 1');
    await fetchTimetableEnd('alpha:A1', 'theoretical');
    assert.deepEqual(fetch.mock.calls.map(call => call.arguments[0]),
        ['/api/stations/alpha%3AA%201/timetable-end', '/api/stations/alpha%3AA1/timetable-end?mode=theoretical']);
});

test('browser data is asked for once at a time, and no answer or failure is kept', async context => {
    const fetch = context.mock.method(globalThis, 'fetch', async () => Response.json({ today: '2030-01-01' }));
    const both = await Promise.all([fetchBrowserData(), fetchBrowserData()]);
    assert.equal(fetch.mock.callCount(), 1);
    assert.equal(both[0], both[1]);
    await fetchBrowserData();
    assert.equal(fetch.mock.callCount(), 2);
    fetch.mock.mockImplementation(async () => new Response(null, { status: 404 }));
    await assert.rejects(fetchBrowserData());
    await assert.rejects(fetchBrowserData());
    assert.equal(fetch.mock.callCount(), 4);
});

test('asking for the browser data does not wait for a request that hangs', async context => {
    let answerShared;
    const fetch = context.mock.method(globalThis, 'fetch', async () => Response.json({ today: '2030-01-02' }));
    fetch.mock.mockImplementationOnce(() => new Promise(resolve => { answerShared = resolve; }));
    const shared = fetchBrowserData();
    assert.deepEqual(await askBrowserData(), { today: '2030-01-02' });
    answerShared(Response.json({ today: '2030-01-01' }));
    assert.deepEqual(await shared, { today: '2030-01-01' });
});
