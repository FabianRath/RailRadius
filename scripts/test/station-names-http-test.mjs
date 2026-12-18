import assert from 'node:assert/strict';
import { test } from 'node:test';
import { postForm } from '../station-names/http.mjs';

test('postForm sends form-encoded fields and returns JSON', async () => {
  const originalFetch = globalThis.fetch;
  let request;
  globalThis.fetch = async (url, options) => {
    request = { url, options };
    return { ok: true, json: async () => ({ elements: [] }) };
  };

  try {
    assert.deepEqual(await postForm('https://example.test', { data: 'a b&c' }, 'application/json'), { elements: [] });
    assert.equal(request.url, 'https://example.test');
    assert.equal(request.options.method, 'POST');
    assert.equal(request.options.headers.Accept, 'application/json');
    assert.equal(request.options.headers['Content-Type'], 'application/x-www-form-urlencoded');
    assert.equal(request.options.body.toString(), 'data=a+b%26c');
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test('postForm rejects unsuccessful responses', async () => {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async () => ({ ok: false, status: 503 });

  try {
    await assert.rejects(postForm('https://example.test', { data: 'query' }, 'application/json'),
      /HTTP 503 for https:\/\/example\.test/);
  } finally {
    globalThis.fetch = originalFetch;
  }
});
