import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
    contentVersionOf, engineWaitMs, MAX_ENGINE_WAIT_MS, matchesServer, mayRunEngine, maxJourneyMinutesOf,
    NO_JOURNEY_LIMIT_MINUTES, stationsOfRows, timeLimited, versionOfPath, wantsPackedTimetable
} from '../js/engine-rules.js';

function desktop(overrides = {}) {
    return { mobile: false, finePointer: true, deviceMemoryGb: 8, hasWorker: true, hasWebAssembly: true,
        ...overrides };
}

test('a desktop with enough memory searches in the browser', () => {
    assert.equal(mayRunEngine(desktop()), true);
});

test('a browser that reports no memory tries', () => {
    assert.equal(mayRunEngine(desktop({ deviceMemoryGb: undefined })), true);
});

test('too little memory stays on the server', () => {
    assert.equal(mayRunEngine(desktop({ deviceMemoryGb: 4 })), false);
});

test('phones and touch-only devices stay on the server', () => {
    assert.equal(mayRunEngine(desktop({ mobile: true })), false);
    assert.equal(mayRunEngine(desktop({ finePointer: false })), false);
});

test('a browser without workers or WebAssembly stays on the server', () => {
    assert.equal(mayRunEngine(desktop({ hasWorker: false })), false);
    assert.equal(mayRunEngine(desktop({ hasWebAssembly: false })), false);
});

test('the journey limit is cut to whole minutes like the server does, none is no limit', () => {
    assert.equal(maxJourneyMinutesOf({ maxJourneyHours: 1.51 }), 90);
    assert.equal(maxJourneyMinutesOf({}), NO_JOURNEY_LIMIT_MINUTES);
});

test('the browser matches the server only with the same data, engine and today', () => {
    const region = { version: 'aaaa', path: '/x', sizeBytes: 1 };
    const server = { engineVersion: 'eeee', today: '2026-11-24' };
    const loaded = { version: 'aaaa', engineVersion: 'eeee', today: '2026-11-24' };
    assert.equal(matchesServer(loaded, region, server), true);
    assert.equal(matchesServer({ ...loaded, version: 'bbbb' }, region, server), false);
    assert.equal(matchesServer({ ...loaded, engineVersion: 'ffff' }, region, server), false);
    assert.equal(matchesServer({ ...loaded, today: '2026-11-25' }, region, server), false);
    assert.equal(matchesServer(null, region, server), false);
});

test('a content version is the first 8 bytes of the SHA-256 in hex, as the server names files', async () => {
    assert.equal(await contentVersionOf(new TextEncoder().encode('abc')), 'ba7816bf8f01cfea');
});

test('the packed timetable is taken only where the address asks for it', () => {
    assert.equal(wantsPackedTimetable('?timetable=packed'), true);
    assert.equal(wantsPackedTimetable('?station=a:1&timetable=packed'), true);
    assert.equal(wantsPackedTimetable(''), false);
    assert.equal(wantsPackedTimetable('?timetable=quick'), false);
});

test('a file\'s path names its content version', () => {
    assert.equal(versionOfPath('/api/browser-data/ba7816bf8f01cfea.pack'), 'ba7816bf8f01cfea');
});

test('a search waits for the engine until five seconds after its load started, then not at all', () => {
    assert.equal(MAX_ENGINE_WAIT_MS, 5000);
    assert.equal(engineWaitMs(10_000, 14_000), 1000);
    assert.equal(engineWaitMs(10_000, 16_000), 0);
});

test('an answer within the time limit comes through', async () => {
    assert.equal(await timeLimited(Promise.resolve(42), 50, 'too slow'), 42);
});

test('no answer within the time limit fails with its message', async () => {
    await assert.rejects(timeLimited(new Promise(() => {}), 10, 'too slow'), { message: 'too slow' });
});

test('the rows of a round name their stations by their place in the region', () => {
    const alpha = { stopId: 'a:1', stopName: 'Alpha', country: 'AT', latitude: 48, longitude: 16 };
    const beta = { stopId: 'b:1', stopName: 'Beta', country: null, latitude: null, longitude: null };
    assert.deepEqual(stationsOfRows(Uint32Array.of(1, 0, 65, 0, 26, 180, 28, 0, 2, 130, 1, 0, 0, 0), [alpha, beta]), [
        { ...beta, transfers: 0, totalDurationMinutes: 65, days: 26, departures: 180, coveredDays: 28 },
        { ...alpha, transfers: 2, totalDurationMinutes: 130, estimatedOnly: true }
    ]);
});
