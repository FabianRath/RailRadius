import { test } from 'node:test';
import assert from 'node:assert/strict';
import { contentVersionOf } from '../js/engine-rules.js';
import { forgetKeptTimetables, keepTimetable, keptTimetable } from '../js/timetable-cache.js';
import { takeTimetable } from '../js/timetable-source.js';

const bytes = text => new TextEncoder().encode(text);
const UPDATE = bytes('update');
const KEPT = bytes('old timetable');

async function pathOf(file, suffix) {
    return `/api/browser-data/${await contentVersionOf(file)}${suffix}`;
}

/** What takeTimetable works with: a server with the region's update, a store, and an update that names its input. */
async function world(overrides = {}) {
    const updatePath = await pathOf(UPDATE, '.update');
    const timetable = { region: 'europe', version: 'v2', updates: [{ from: 'v1', path: updatePath }] };
    const served = new Map([[updatePath, [UPDATE]]]);
    const stored = new Map();
    const asked = [];
    const told = [];
    const io = {
        kept: async region => stored.get(region) ?? null,
        updating: on => told.push(on),
        fetchBytes: async (path, { cache }) => {
            asked.push(`${path} ${cache}`);
            const answers = served.get(path);
            if (!answers) throw new Error(`HTTP 404 for ${path}`);
            return answers.length > 1 ? answers.shift() : answers[0];
        },
        update: async (old, update) => bytes(`updated with ${new TextDecoder().decode(await update)}`),
        ...overrides
    };
    return { timetable, io, served, stored, asked, told, updatePath };
}

const textOf = ({ file }) => new TextDecoder().decode(file);

test('without a kept file only the quick file is left, and no other file is loaded', async () => {
    const { timetable, io, asked, told } = await world();

    assert.equal(await takeTimetable(timetable, true, io), null);
    assert.deepEqual(asked, []);
    assert.deepEqual(told, []);
});

test('the kept file of the same version is taken without a download', async () => {
    const { timetable, io, stored, asked } = await world();
    stored.set('europe', { version: 'v2', file: KEPT });

    assert.equal((await takeTimetable(timetable, true, io)).how, 'kept');
    assert.deepEqual(asked, []);
});

test('a kept file of an earlier version is updated, saying so before and after', async () => {
    const { timetable, io, stored, asked, told, updatePath } = await world();
    stored.set('europe', { version: 'v1', file: KEPT });

    const taken = await takeTimetable(timetable, true, io);

    assert.equal(taken.how, 'updated');
    assert.equal(textOf(taken), 'updated with update');
    assert.deepEqual(asked, [`${updatePath} default`]);
    assert.deepEqual(told, [true, false]);
});

for (const [what, breakIt] of [
    ['is missing', ({ served, updatePath }) => served.delete(updatePath)],
    ['is cut short', ({ served, updatePath }) => served.set(updatePath, [UPDATE.slice(1)])],
    ['has a changed byte', ({ served, updatePath }) => served.set(updatePath, [bytes('updatE')])],
    ['does not apply', ({ io }) => {
        io.update = async (old, update) => { await update; throw new Error('The update is of another file'); };
    }],
    ['never arrives, as on a lost connection', ({ io }) => {
        io.fetchBytes = async () => { throw new TypeError('lost'); };
    }]
]) {
    test(`where the update ${what}, only the quick file is left`, async context => {
        context.mock.method(console, 'warn', () => {});
        const made = await world();
        made.stored.set('europe', { version: 'v1', file: KEPT });
        breakIt(made);

        assert.equal(await takeTimetable(made.timetable, true, made.io), null);
        assert.deepEqual(made.told, [true, false]);
    });
}

test('after an update took too long none is tried', async () => {
    const { timetable, io, stored, asked } = await world();
    stored.set('europe', { version: 'v1', file: KEPT });

    assert.equal(await takeTimetable(timetable, false, io), null);
    assert.deepEqual(asked, []);
});

test('a kept version the server has no update from leaves the quick file', async () => {
    const { timetable, io, stored, asked } = await world();
    stored.set('europe', { version: 'v0', file: KEPT });

    assert.equal(await takeTimetable(timetable, true, io), null);
    assert.equal(await takeTimetable({ ...timetable, updates: undefined }, true, io), null);
    assert.deepEqual(asked, []);
});

test('an update damaged the first time only is asked for again, past the cache', async context => {
    context.mock.method(console, 'warn', () => {});
    const { timetable, io, served, stored, asked, updatePath } = await world();
    stored.set('europe', { version: 'v1', file: KEPT });
    served.set(updatePath, [bytes('updatE'), UPDATE]);

    assert.equal((await takeTimetable(timetable, true, io)).how, 'updated');
    assert.deepEqual(asked, [`${updatePath} default`, `${updatePath} reload`]);
});

/** A Cache API in memory, which refuses everything where `refuses` says so. */
function fakeCaches(entries, refuses = false) {
    return { open: async () => {
        if (refuses) throw new DOMException('no storage', 'SecurityError');
        return {
            match: async address => entries.get(address)?.clone(),
            put: async (address, response) => { entries.set(address, response); },
            keys: async () => [...entries.keys()].map(address => ({ url: `https://railradius.test${address}` })),
            delete: async request => entries.delete(new URL(request.url).pathname)
        };
    }, has: async () => entries.size > 0 };
}

test('a kept file comes back with its version, unless its bytes changed', async context => {
    const entries = new Map();
    globalThis.caches = fakeCaches(entries);
    context.after(() => delete globalThis.caches);

    await keepTimetable('europe', 'v1', KEPT);
    assert.deepEqual(await keptTimetable('europe'), { version: 'v1', file: KEPT });

    const [address, response] = [...entries][0];
    entries.set(address, new Response(bytes('old timetablE'), { headers: response.headers }));
    assert.equal(await keptTimetable('europe'), null);
});

test('a browser that refuses storage keeps nothing and goes on', async context => {
    context.mock.method(console, 'warn', () => {});
    globalThis.caches = fakeCaches(new Map(), true);
    context.after(() => delete globalThis.caches);

    await keepTimetable('europe', 'v1', KEPT);

    assert.equal(await keptTimetable('europe'), null);
});

test('the kept files of regions the server no longer lists are removed', async context => {
    const entries = new Map();
    globalThis.caches = fakeCaches(entries);
    context.after(() => delete globalThis.caches);
    await keepTimetable('europe', 'v1', KEPT);
    await keepTimetable('east asia', 'v1', KEPT);
    await keepTimetable('atlantis', 'v1', KEPT);

    await forgetKeptTimetables([{ region: 'europe' }, { region: 'east asia' }]);

    assert.equal(await keptTimetable('atlantis'), null);
    assert.equal(entries.size, 2);
});

test('a browser that refuses storage has nothing to remove', async context => {
    context.mock.method(console, 'warn', () => {});
    globalThis.caches = fakeCaches(new Map([['x', 'y']]), true);
    context.after(() => delete globalThis.caches);

    await forgetKeptTimetables([]);
});
