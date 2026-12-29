import assert from 'node:assert/strict';
import { afterEach, beforeEach, mock, test } from 'node:test';
import { overpass } from '../lib/http.mjs';

const originalFetch = globalThis.fetch;
let requests;

/** Answers the requests with these statuses in turn, the last one for every request after them. */
function answerWith(...statuses) {
  globalThis.fetch = async (url, options) => {
    const status = statuses[Math.min(requests.length, statuses.length - 1)];
    requests.push({ url, options });
    return { ok: status === 200, status, json: async () => ({ elements: [] }) };
  };
}

/** Settles the request, letting every retry pause pass at once. */
async function settle(promise) {
  let done = false;
  promise.then(() => { done = true; }, () => { done = true; });
  while (!done) {
    await new Promise(resolve => setImmediate(resolve));
    mock.timers.tick(10 * 60_000);
  }
  return promise;
}

beforeEach(() => {
  requests = [];
  mock.timers.enable({ apis: ['setTimeout'] });
  mock.method(console, 'error', () => {});
});

afterEach(() => {
  globalThis.fetch = originalFetch;
  mock.timers.reset();
  mock.restoreAll();
});

test('overpass posts the query form-encoded to the public Overpass server and returns JSON', async () => {
  answerWith(200);
  assert.deepEqual(await overpass('a b&c'), { elements: [] });
  const [request] = requests;
  assert.equal(request.url, 'https://overpass-api.de/api/interpreter');
  assert.equal(request.options.method, 'POST');
  assert.equal(request.options.headers.Accept, 'application/json');
  assert.equal(request.options.headers['Content-Type'], 'application/x-www-form-urlencoded');
  assert.equal(request.options.headers['User-Agent'], 'railradius-data-scripts');
  assert.equal(request.options.body.toString(), 'data=a+b%26c');
});

test('overpass retries while the server is busy', async () => {
  answerWith(429, 504, 200);
  assert.deepEqual(await settle(overpass('q')), { elements: [] });
  assert.equal(requests.length, 3);
});

test('overpass gives up after six busy answers', async () => {
  answerWith(503);
  await assert.rejects(settle(overpass('q')),
    /HTTP 503 for https:\/\/overpass-api\.de\/api\/interpreter after 6 attempts/);
  assert.equal(requests.length, 6);
});

test('overpass refuses an answer that its own time or memory limit cut short', async () => {
  const remark = 'runtime error: Query timed out in "query" at line 1 after 181 seconds.';
  globalThis.fetch = async () => ({ ok: true, status: 200, json: async () => ({ elements: [{ id: 1 }], remark }) });
  await assert.rejects(overpass('q'), /partial answer: runtime error: Query timed out/);
});

test('overpass retries a request that got no answer at all', async () => {
  globalThis.fetch = async (url, options) => {
    requests.push({ url, options });
    // What Node throws when the server has not answered within 300 s
    if (requests.length === 1) throw new TypeError('fetch failed');
    return { ok: true, status: 200, json: async () => ({ elements: [] }) };
  };
  assert.deepEqual(await settle(overpass('q')), { elements: [] });
  assert.equal(requests.length, 2);
});

test('overpass does not repeat a rejected query', async () => {
  answerWith(400);
  await assert.rejects(overpass('q'), /HTTP 400 .* after 1 attempts/);
  assert.equal(requests.length, 1);
});
