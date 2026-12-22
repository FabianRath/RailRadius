import assert from 'node:assert/strict';
import { afterEach, beforeEach, mock, test } from 'node:test';
import { overpass, postForm } from '../lib/http.mjs';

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

test('postForm sends form-encoded fields and returns JSON', async () => {
  answerWith(200);
  assert.deepEqual(await postForm('https://example.test', { data: 'a b&c' }, 'application/json'), { elements: [] });
  const [request] = requests;
  assert.equal(request.url, 'https://example.test');
  assert.equal(request.options.method, 'POST');
  assert.equal(request.options.headers.Accept, 'application/json');
  assert.equal(request.options.headers['Content-Type'], 'application/x-www-form-urlencoded');
  assert.equal(request.options.headers['User-Agent'], 'railradius-data-scripts');
  assert.equal(request.options.body.toString(), 'data=a+b%26c');
});

test('postForm retries while the server is busy', async () => {
  answerWith(429, 504, 200);
  assert.deepEqual(await settle(postForm('https://example.test', { data: 'q' }, 'application/json')), { elements: [] });
  assert.equal(requests.length, 3);
});

test('postForm gives up after six busy answers', async () => {
  answerWith(503);
  await assert.rejects(settle(postForm('https://example.test', { data: 'q' }, 'application/json')),
    /HTTP 503 for https:\/\/example\.test after 6 attempts/);
  assert.equal(requests.length, 6);
});

test('postForm does not repeat a rejected query', async () => {
  answerWith(400);
  await assert.rejects(postForm('https://example.test', { data: 'q' }, 'application/json'), /HTTP 400 .* after 1 attempts/);
  assert.equal(requests.length, 1);
});

test('overpass posts the query to the public Overpass server', async () => {
  answerWith(200);
  await overpass('[out:json];node(1);out;');
  assert.equal(requests[0].url, 'https://overpass-api.de/api/interpreter');
  assert.equal(requests[0].options.body.get('data'), '[out:json];node(1);out;');
});
