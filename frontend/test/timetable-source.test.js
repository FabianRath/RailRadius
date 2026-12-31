import { test } from 'node:test';
import assert from 'node:assert/strict';
import { contentVersionOf } from '../js/engine-rules.js';
import { keepTimetable, keptTimetable } from '../js/timetable-cache.js';
import { takeTimetable } from '../js/timetable-source.js';

const bytes = text => new TextEncoder().encode(text);
const PACKED = bytes('packed');
const UPDATE = bytes('update');
const KEPT = bytes('old timetable');

async function pathOf(file, suffix) {
    return `/api/browser-data/${await contentVersionOf(file)}${suffix}`;
}

/** What takeTimetable works with: a server with the region's files, a store, and an unpacker that names its input. */
async function world(overrides = {}) {
    const packPath = await pathOf(PACKED, '.pack');
    const updatePath = await pathOf(UPDATE, '.update');
    const timetable = { region: 'europe', version: 'v2',
        packed: { path: packPath, updates: [{ from: 'v1', path: updatePath }] } };
    const served = new Map([[packPath, [PACKED]], [updatePath, [UPDATE]]]);
    const stored = new Map();
    const asked = [];
    const io = {
        kept: async region => stored.get(region) ?? null,
        keep: async (region, version, file) => { stored.set(region, { version, file }); },
        fetchBytes: async (path, { cache }) => {
            asked.push(`${path} ${cache}`);
            const answers = served.get(path);
            if (!answers) throw new Error(`HTTP 404 for ${path}`);
            return answers.length > 1 ? answers.shift() : answers[0];
        },
        unpack: async file => bytes(`unpacked ${new TextDecoder().decode(file)}`),
        update: async (old, update) => bytes(`updated with ${new TextDecoder().decode(update)}`),
        ...overrides
    };
    return { timetable, io, served, stored, asked, packPath, updatePath };
}

const textOf = ({ file }) => new TextDecoder().decode(file);

test('without a kept file the packed one is unpacked and kept', async () => {
    const { timetable, io, stored } = await world();

    const taken = await takeTimetable(timetable, io);

    assert.equal(taken.how, 'packed');
    assert.equal(textOf(taken), 'unpacked packed');
    assert.equal(stored.get('europe').version, 'v2');
});

test('the kept file of the same version is taken without a download', async () => {
    const { timetable, io, stored, asked } = await world();
    stored.set('europe', { version: 'v2', file: KEPT });

    assert.equal((await takeTimetable(timetable, io)).how, 'kept');
    assert.deepEqual(asked, []);
});

test('a kept file of an earlier version is updated and kept', async () => {
    const { timetable, io, stored, asked, updatePath } = await world();
    stored.set('europe', { version: 'v1', file: KEPT });

    const taken = await takeTimetable(timetable, io);

    assert.equal(textOf(taken), 'updated with update');
    assert.deepEqual(asked, [`${updatePath} default`]);
    assert.equal(stored.get('europe').version, 'v2');
});

for (const [what, breakIt] of [
    ['is missing', ({ served, updatePath }) => served.delete(updatePath)],
    ['is cut short', ({ served, updatePath }) => served.set(updatePath, [UPDATE.slice(1)])],
    ['has a changed byte', ({ served, updatePath }) => served.set(updatePath, [bytes('updatE')])],
    ['does not apply', ({ io }) => { io.update = async () => { throw new Error('The update is of another file'); }; }]
]) {
    test(`where the update ${what}, the packed file is taken`, async context => {
        context.mock.method(console, 'warn', () => {});
        const made = await world();
        made.stored.set('europe', { version: 'v1', file: KEPT });
        breakIt(made);

        assert.equal(textOf(await takeTimetable(made.timetable, made.io)), 'unpacked packed');
    });
}

test('a kept version the server has no update from is loaded whole', async () => {
    const { timetable, io, stored, asked, packPath } = await world();
    stored.set('europe', { version: 'v0', file: KEPT });

    assert.equal((await takeTimetable(timetable, io)).how, 'packed');
    assert.deepEqual(asked, [`${packPath} default`]);
});

test('a file damaged the first time only is asked for again, past the cache', async context => {
    context.mock.method(console, 'warn', () => {});
    const { timetable, io, served, asked, packPath } = await world();
    served.set(packPath, [bytes('packeD'), PACKED]);

    assert.equal((await takeTimetable(timetable, io)).how, 'packed');
    assert.deepEqual(asked, [`${packPath} default`, `${packPath} reload`]);
});

for (const [what, answers] of [['missing', null], ['cut short', [PACKED.slice(1)]], ['changed', [bytes('packeD')]]]) {
    test(`a packed file that is ${what} fails, and nothing is unpacked or kept`, async context => {
        context.mock.method(console, 'warn', () => {});
        const { timetable, io, served, stored, packPath } = await world({ unpack: async () => assert.fail() });
        if (answers) served.set(packPath, answers);
        else served.delete(packPath);

        await assert.rejects(takeTimetable(timetable, io));
        assert.equal(stored.size, 0);
    });
}

test('a lost connection fails, so that the quick file is tried', async context => {
    context.mock.method(console, 'warn', () => {});
    const { timetable, io, stored } = await world({ fetchBytes: async () => { throw new TypeError('lost'); } });
    stored.set('europe', { version: 'v1', file: KEPT });

    await assert.rejects(takeTimetable(timetable, io), /lost/);
});

test('a server without a packed file, as an older one is, fails', async () => {
    const { timetable, io } = await world();

    await assert.rejects(takeTimetable({ ...timetable, packed: undefined }, io), /No packed file/);
});

/** A Cache API in memory, which refuses everything where `refuses` says so. */
function fakeCaches(entries, refuses = false) {
    return { open: async () => {
        if (refuses) throw new DOMException('no storage', 'SecurityError');
        return {
            match: async address => entries.get(address)?.clone(),
            put: async (address, response) => { entries.set(address, response); }
        };
    } };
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
