import assert from 'node:assert/strict';
import { test } from 'node:test';
import { UPDATE_TIMEOUT_MS } from '../js/engine-rules.js';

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

/** A page whose engine is under way to load, on a clock the test moves. */
async function loadingPage(context) {
    const { startBrowserEngine } = await newPage(context);
    context.mock.timers.enable({ apis: ['setTimeout'] });
    startBrowserEngine(PLACE);
    await settled();
    const engine = FakeWorker.started;
    const say = data => engine.onmessage({ data: { id: engine.message.id, ...data } });
    return { engine, say };
}

test('a first load has no limit, however long the quick file takes', async context => {
    await loadingPage(context);

    context.mock.timers.tick(10 * UPDATE_TIMEOUT_MS);
    await settled();

    assert.equal(FakeWorker.sent.length, 1);
});

test('an update that takes too long is given up with its worker, and none is tried again', async context => {
    const { engine, say } = await loadingPage(context);
    say({ type: 'updating', on: true });

    context.mock.timers.tick(UPDATE_TIMEOUT_MS);
    await settled();

    assert.notEqual(FakeWorker.started, engine);
    assert.deepEqual(FakeWorker.sent.map(message => message.ways),
        [{ update: true, packed: false }, { update: false, packed: false }]);
});

test('an update that ends in time leaves the worker to load what it does next', async context => {
    const { say } = await loadingPage(context);
    say({ type: 'updating', on: true });
    say({ type: 'updating', on: false });

    context.mock.timers.tick(10 * UPDATE_TIMEOUT_MS);
    await settled();

    assert.equal(FakeWorker.sent.length, 1);
});
