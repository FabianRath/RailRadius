import { test } from 'node:test';
import assert from 'node:assert/strict';
import { contentVersionOf } from '../js/engine-rules.js';
import { forgetKeptTimetables, keepTimetable, keptTimetable } from '../js/timetable-cache.js';
import { takeTimetable } from '../js/timetable-source.js';

const bytes = text => new TextEncoder().encode(text);
const PACKED = bytes('packed');
const UPDATE = bytes('update');
const KEPT = bytes('old timetable');

async function pathOf(file, suffix) {
    return `/api/browser-data/${await contentVersionOf(file)}${suffix}`;
}

const UPDATES = { update: true, packed: false };
const WITH_PACKED = { update: true, packed: true };

/** What takeTimetable works with: a server with the region's files, a store, and an unpacker that names its input. */
async function world(overrides = {}) {
    const packPath = await pathOf(PACKED, '.pack');
    const updatePath = await pathOf(UPDATE, '.update');
    const timetable = { region: 'europe', version: 'v2',
        packed: { path: packPath, updates: [{ from: 'v1', path: updatePath }] } };
    const served = new Map([[packPath, [PACKED]], [updatePath, [UPDATE]]]);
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
        unpack: async file => bytes(`unpacked ${new TextDecoder().decode(file)}`),
        update: async (old, update) => bytes(`updated with ${new TextDecoder().decode(await update)}`),
        ...overrides
    };
    return { timetable, io, served, stored, asked, told, packPath, updatePath };
}

const textOf = ({ file }) => new TextDecoder().decode(file);

test('without a kept file only the quick file is left, and no other file is loaded', async () => {
    const { timetable, io, asked, told } = await world();

    assert.equal(await takeTimetable(timetable, UPDATES, io), null);
    assert.deepEqual(asked, []);
    assert.deepEqual(told, []);
});

test('the kept file of the same version is taken without a download', async () => {
    const { timetable, io, stored, asked } = await world();
    stored.set('europe', { version: 'v2', file: KEPT });

    assert.equal((await takeTimetable(timetable, UPDATES, io)).how, 'kept');
    assert.deepEqual(asked, []);
});

test('a kept file of an earlier version is updated, saying so before and after', async () => {
    const { timetable, io, stored, asked, told, updatePath } = await world();
    stored.set('europe', { version: 'v1', file: KEPT });

    const taken = await takeTimetable(timetable, UPDATES, io);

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

        assert.equal(await takeTimetable(made.timetable, UPDATES, made.io), null);
        assert.deepEqual(made.told, [true, false]);
    });
}

test('after an update took too long none is tried', async () => {
    const { timetable, io, stored, asked } = await world();
    stored.set('europe', { version: 'v1', file: KEPT });

    assert.equal(await takeTimetable(timetable, { update: false, packed: false }, io), null);
    assert.deepEqual(asked, []);
});

test('a kept version the server has no update from, or no packed file for, leaves the quick file', async () => {
    const { timetable, io, stored, asked } = await world();
    stored.set('europe', { version: 'v0', file: KEPT });

    assert.equal(await takeTimetable(timetable, UPDATES, io), null);
    assert.equal(await takeTimetable({ ...timetable, packed: undefined }, WITH_PACKED, io), null);
    assert.deepEqual(asked, []);
});

test('a page asked for the packed file takes it before the quick one', async () => {
    const { timetable, io, asked, packPath } = await world();

    const taken = await takeTimetable(timetable, WITH_PACKED, io);

    assert.equal(taken.how, 'packed');
    assert.equal(textOf(taken), 'unpacked packed');
    assert.deepEqual(asked, [`${packPath} default`]);
});

test('a file damaged the first time only is asked for again, past the cache', async context => {
    context.mock.method(console, 'warn', () => {});
    const { timetable, io, served, asked, packPath } = await world();
    served.set(packPath, [bytes('packeD'), PACKED]);

    assert.equal((await takeTimetable(timetable, WITH_PACKED, io)).how, 'packed');
    assert.deepEqual(asked, [`${packPath} default`, `${packPath} reload`]);
});

for (const [what, answers] of [['missing', null], ['cut short', [PACKED.slice(1)]], ['changed', [bytes('packeD')]]]) {
    test(`a packed file that is ${what} fails, and nothing is unpacked`, async context => {
        context.mock.method(console, 'warn', () => {});
        const { timetable, io, served, packPath } = await world({ unpack: async () => assert.fail() });
        if (answers) served.set(packPath, answers);
        else served.delete(packPath);

        await assert.rejects(takeTimetable(timetable, WITH_PACKED, io), /HTTP 404|Damaged/);
    });
}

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
