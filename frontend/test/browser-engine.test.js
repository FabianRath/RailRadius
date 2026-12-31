import assert from 'node:assert/strict';
import { test } from 'node:test';

const SERVER = { version: 'v1', path: '/data', engineVersion: 'e1', today: '2030-01-01' };
const PLACE = { latitude: 1, longitude: 2 };

/** A worker that keeps what it is sent, for the test to answer. */
class FakeWorker {
    static sent = [];

    postMessage(message) {
        FakeWorker.sent.push(message);
        this.message = message;
        FakeWorker.started = this;
    }

    terminate() {}
}

/** Lets the promises settle. */
function settled() {
    return new Promise(resolve => setImmediate(resolve));
}

/** The module as a new page has it, with what it needs of a browser; the test's name keeps it apart from others'. */
function newPage(context) {
    context.mock.method(console, 'warn', () => {});
    context.mock.method(console, 'log', () => {});
    context.mock.method(globalThis, 'fetch', async () => Response.json(SERVER));
    FakeWorker.sent = [];
    Object.assign(globalThis, {
        Worker: FakeWorker, matchMedia: () => ({ matches: true }), localStorage: { setItem() {} },
        location: { search: '' }
    });
    return import(`../js/browser-engine.js?${encodeURIComponent(context.name)}`);
}

test('a region that fails to download is asked for again', async context => {
    const { startBrowserEngine } = await newPage(context);
    startBrowserEngine(PLACE);
    await settled();
    const { id } = FakeWorker.started.message;
    FakeWorker.started.onmessage({ data: { id, type: 'failed', message: 'HTTP 404', download: true } });
    await settled();

    startBrowserEngine(PLACE);
    await settled();

    assert.deepEqual(FakeWorker.sent.map(message => message.type), ['load', 'load']);
});

test('a search ends as soon as a helper of the engine stops, and the server gets the later ones', async context => {
    const { searchInBrowser, startBrowserEngine, waitForBrowserEngine } = await newPage(context);
    startBrowserEngine(PLACE);
    await settled();
    const engine = FakeWorker.started;
    const { port1: helper, port2: port } = new MessageChannel();
    engine.onmessage({ data: { type: 'helper', port } });
    const stations = JSON.stringify([{ stopId: 'a', ...PLACE }]);
    engine.onmessage({ data: { id: engine.message.id, type: 'done', result: { engineVersion: 'e1', stations } } });
    await settled();

    const search = searchInBrowser({ id: 'a' }, { stationId: 'a' }, () => {});
    helper.postMessage('RuntimeError: memory access out of bounds');

    await assert.rejects(search, /The browser engine was stopped/);
    assert.equal(engine.message.type, 'search');
    assert.equal(await waitForBrowserEngine({ id: 'a', ...PLACE }), false);
    helper.close();
});
