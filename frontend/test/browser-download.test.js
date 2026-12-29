import assert from 'node:assert/strict';
import { test } from 'node:test';
import { startBrowserEngine } from '../js/browser-engine.js';

const SERVER = { version: 'v1', path: '/data', engineVersion: 'e1', today: '2030-01-01' };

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

test('a region that fails to download is asked for again', async context => {
    context.mock.method(console, 'warn', () => {});
    context.mock.method(globalThis, 'fetch', async () => Response.json(SERVER));
    Object.assign(globalThis, {
        Worker: FakeWorker, matchMedia: () => ({ matches: true }), localStorage: { setItem() {} }
    });
    startBrowserEngine({ latitude: 1, longitude: 2 });
    await settled();
    const { id } = FakeWorker.started.message;
    FakeWorker.started.onmessage({ data: { id, type: 'failed', message: 'HTTP 404', download: true } });
    await settled();

    startBrowserEngine({ latitude: 1, longitude: 2 });
    await settled();

    assert.deepEqual(FakeWorker.sent.map(message => message.type), ['load', 'load']);
});
