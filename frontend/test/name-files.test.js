// The page's loading of the names files, on the files and answers the server packs (map-names/recorded.json)
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

import { NameFiles, numberedRequest, numberKey } from '../js/name-files.js';
import { nameService } from '../js/name-tables.js';

const recorded = JSON.parse(await readFile(
    new URL('../../backend/src/test/resources/map-names/recorded.json', import.meta.url), 'utf8'));
const { bounds, files, answer } = recorded.packed.world;
const EVENTS = recorded.answers.world;
const VERSION = 'v1';
const WORLD = [[-180, -85], [180, 85]];
const inputs = new Map(recorded.regions.world.map(([id, name, country]) => [id, { name, country }]));

const bytesOf = base64 => Uint8Array.from(atob(base64), letter => letter.charCodeAt(0));

/** NameFiles on the recorded files; `fails` names the files that don't come. */
function namesFiles(fails = () => false) {
    const asked = [];
    const shown = new Map();
    const answerTo = nameService();
    const load = path => {
        asked.push(path);
        const [, version, region, name] = path.match(/^\/tiles\/names\/(\w+)\/([\w-]+)\/(.+)$/);
        const file = files[name];
        if (version !== VERSION || region !== 'world' || file === undefined || fails(name)) {
            return Promise.reject(new Error(`HTTP 404 for ${path}`));
        }
        return Promise.resolve(file);
    };
    const names = new NameFiles({
        json: async path => structuredClone(await load(path)),
        bytes: async path => bytesOf(await load(path)),
        unpack: async request => answerTo(request),
        language: () => 'de',
        named: (key, name) => shown.set(key, name),
        changed: () => {}
    });
    return { names, asked, shown };
}

async function readAll(names) {
    const search = { told: numberedRequest('', undefined, []).told, timed: true };
    const stations = [];
    for (const [i, event] of EVENTS.entries()) {
        const table = i === 0 ? { version: VERSION, region: 'world', bounds } : undefined;
        stations.push(...await names.read(search, { table, packed: answer[i], transfers: event.transfers }));
    }
    return stations;
}

/** The names and countries the answered stations should get, in no order. */
const expected = () => EVENTS.flatMap(event => event.stations).map(({ id }) => inputs.get(id))
    .map(({ name, country }) => `${name} ${country}`).sort();

test('the stations of a numbered answer are named from the files, their keys theirs', async () => {
    const { names, shown } = namesFiles();
    const stations = await readAll(names);
    assert.ok(stations.every(station => station.stopName === undefined));
    assert.equal(stations[0].stopId, numberKey(VERSION, 'world', stations[0].number));

    await names.name(stations);

    assert.deepEqual(stations.map(({ stopName, country }) => `${stopName} ${country}`).sort(), expected());
    const vienna = stations.find(station => station.stopName === 'Wien Meidling');
    assert.equal(shown.get(vienna.stopId), 'Vienna Meidling');
    assert.equal(names.version, VERSION);
});

test('only the files that hold the asked stations are loaded, each once', async () => {
    const { names, asked } = namesFiles();
    const stations = await readAll(names);
    const hub = stations.find(station => station.number === 0);

    await names.name([hub]);
    assert.deepEqual(asked, [`/tiles/names/v1/world/hubs-de.json`]);

    await Promise.all([names.name(stations), names.name(stations)]);
    assert.equal(asked.length, new Set(asked).size);
});

test('a file that does not come fails the naming, leaves no name, and is asked for again', async () => {
    let lost = true;
    const { names } = namesFiles(name => lost && name === 'next.bin');
    const stations = await readAll(names);

    await assert.rejects(names.name(stations), /404/);
    assert.ok(stations.every(station => station.stopName === undefined));
    lost = false;
    await names.name(stations);

    assert.ok(stations.every(station => station.stopName !== undefined));
});

test('the map names what a view shows, more of it closer in', async () => {
    const { names } = namesFiles();
    names.use(VERSION);

    await names.show('world', WORLD, 5);
    const hubs = names.labels().length;
    await names.show('world', WORLD, 10);

    assert.ok(hubs > 0 && names.labels().length === recorded.regions.world.length, `${hubs} hubs`);
    assert.deepEqual(names.labels().map(({ name }) => name).sort(), [...inputs.values()].map(({ name }) => name).sort());
    names.use('v2');
    assert.deepEqual(names.labels(), []);
});

test('a search tells the version and, a bit each, the blocks whose places the page has', async () => {
    const { names } = namesFiles();
    assert.deepEqual(names.request('world').params, { numbers: '' });

    names.use(VERSION);
    await names.show('world', WORLD, 6);

    // Blocks 0 and 1
    assert.deepEqual(names.request('world').params, { numbers: VERSION, known: 'world:Aw' });
    assert.deepEqual(numberedRequest('v1', 'europe', [0, 1, 9]).params, { numbers: 'v1', known: 'europe:AwI' });
});
