// Reads what the server packs: map-names/recorded.json is written and checked by RecordedNamesTest
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

import { blockOfNumber, FIRST_CELL_BLOCK } from '../js/label-grid.js';
import { NameTables, numberedRequest } from '../js/name-tables.js';

const recorded = JSON.parse(await readFile(
    new URL('../../backend/src/test/resources/map-names/recorded.json', import.meta.url), 'utf8'));
const VERSION = 'v1';
// A place moves by 1 m at most, a hub's by its rounding to 5 decimals
const PLACE_TOLERANCE_DEG = 2e-5;

const bytesOf = base64 => Uint8Array.from(atob(base64), letter => letter.charCodeAt(0));
const inputs = region => new Map(recorded.regions[region].map(([id, name, country, latitude, longitude, importance]) =>
    [id, { id, name, country, latitude, longitude, importance }]));

/** Unpacks all files of a region; its stations by number. */
function unpackAll(tables, region) {
    const { files } = recorded.packed[region];
    tables.use(VERSION);
    const started = tables.start(VERSION, region, files['hubs-de.json'], bytesOf(files['next.bin']));
    const stations = [...started.stations];
    for (let block = FIRST_CELL_BLOCK; block < started.firstNumbers.length - 1; block++) {
        const { cell, half } = { cell: block - FIRST_CELL_BLOCK >> 1, half: block - FIRST_CELL_BLOCK & 1 };
        const file = files[`${cell}-${[8, 10][half]}.bin`];
        if (file === undefined) continue;
        stations.push(...tables.unpack(VERSION, region, block, bytesOf(file)).stations);
    }
    assert.deepEqual(stations.map(({ number }) => number), stations.map((_, i) => i));
    return { stations, started };
}

function assertNear(actual, expected) {
    assert.ok(Math.abs(actual.latitude - expected.latitude) < PLACE_TOLERANCE_DEG
        && Math.abs(actual.longitude - expected.longitude) < PLACE_TOLERANCE_DEG,
        `${expected.id} lies at ${actual.latitude}, ${actual.longitude}`);
}

/** Reads the region's recorded events and holds them to the input; names tells which station a number is. */
function assertAnswer(tables, region, answer, told, names) {
    const byName = new Map([...inputs(region).values()].map(station => [station.name, station]));
    recorded.answers[region].forEach((event, i) => {
        const { bounds } = recorded.packed[region];
        const table = i === 0 ? { version: VERSION, region, bounds } : undefined;
        const { stations } = tables.readAnswer({ table, packed: answer[i], transfers: event.transfers }, told, true);

        const read = new Map(stations.map(station => [byName.get(names[station.number].name).id, station]));
        assert.equal(read.size, event.stations.length);
        for (const sent of event.stations) {
            const station = read.get(sent.id);
            assertNear(station, inputs(region).get(sent.id));
            assert.equal(station.transfers, event.transfers);
            assert.equal(station.totalDurationMinutes, sent.minutes);
            assert.equal(station.estimatedOnly ?? false, sent.estimated);
            assert.equal(station.untimed ?? false, sent.untimed);
            assert.equal(station.days, sent.coveredDays > 0 ? sent.days : undefined);
            assert.equal(station.departures, sent.coveredDays > 0 ? sent.departures : undefined);
            const endsEarly = event.stations.some(other => other.coveredDays > 0 && other.coveredDays < 28);
            assert.equal(station.coveredDays, endsEarly ? sent.coveredDays : undefined);
        }
    });
}

for (const region of Object.keys(recorded.regions)) {
    test(`the names, countries and places of region ${region} are read as the server packed them`, () => {
        const { stations } = unpackAll(new NameTables(), region);

        const expected = inputs(region);
        const byName = new Map([...expected.values()].map(station => [station.name, station]));
        assert.equal(stations.length, expected.size);
        for (const station of stations) {
            const input = byName.get(station.name);
            assert.deepEqual([station.country, station.importance], [input.country, input.importance]);
            assertNear(station, input);
        }
    });

    test(`a numbered answer of region ${region} is read with the places it brings`, () => {
        const names = unpackAll(new NameTables(), region).stations;
        const tables = new NameTables();
        const { told } = numberedRequest('', null, []);

        assertAnswer(tables, region, recorded.packed[region].answer, told, names);
    });

    test(`a numbered answer of region ${region} leaves out the places the page told it has`, () => {
        const tables = new NameTables();
        const { stations } = unpackAll(tables, region);
        const blocks = Array.from({ length: stations.length }, (_, i) => i);
        const known = tables.knownOf(region).blocks;
        const { firstNumbers } = tables.regions.get(region);
        assert.ok(blocks.every(number => known.has(blockOfNumber(firstNumbers, number))));
        const all = Array.from({ length: firstNumbers.length - 1 }, (_, block) => block);

        const told = { version: VERSION, region, blocks: all };
        all.forEach(block => tables.knownOf(region).blocks.add(block));

        assertAnswer(tables, region, recorded.packed[region].answerWithKnownPlaces, told, stations);
    });
}

test('names files that arrive while an answer is running do not change how it is read', () => {
    const region = 'world';
    const names = unpackAll(new NameTables(), region).stations;
    const tables = new NameTables();
    tables.use(VERSION);
    const { told } = numberedRequest(VERSION, region, []);
    const { bounds, files, answer } = recorded.packed[region];
    const [first, second] = recorded.answers[region];
    tables.readAnswer({ table: { version: VERSION, region, bounds }, packed: answer[0], transfers: first.transfers },
        told, true);

    tables.start(VERSION, region, files['hubs-de.json'], bytesOf(files['next.bin']));
    const { stations } = tables.readAnswer({ packed: answer[1], transfers: second.transfers }, told, true);

    assert.equal(stations.length, second.stations.length);
    for (const station of stations) assertNear(station, inputs(region).get(second.stations.find(sent =>
        inputs(region).get(sent.id).name === names[station.number].name).id));
});

test('a damaged or cut file or answer is refused instead of read wrong', () => {
    const { files, bounds, answer } = recorded.packed.world;
    const next = bytesOf(files['next.bin']);
    const damaged = next.slice();
    damaged[damaged.length >> 1] ^= 1;
    const tables = new NameTables();
    tables.use(VERSION);

    for (const bytes of [damaged, next.subarray(0, next.length - 3), new Uint8Array(0)]) {
        assert.throws(() => tables.start(VERSION, 'world', files['hubs-de.json'], bytes), /damaged or cut/);
    }
    assert.equal(tables.regions.size, 0);
    const table = { version: VERSION, region: 'world', bounds };
    const { told } = numberedRequest('', null, []);
    assert.throws(() => tables.readAnswer({ table, packed: answer[0].slice(0, -8), transfers: 0 }, told, true),
        /damaged or cut/);
});

test('files of another version are refused and forget what was known', () => {
    const tables = new NameTables();
    unpackAll(tables, 'world');
    const { files } = recorded.packed.world;

    tables.use('v2');

    assert.equal(tables.knownOf('world').blocks.size, 0);
    assert.throws(() => tables.start(VERSION, 'world', files['hubs-de.json'], bytesOf(files['next.bin'])), /outdated/);
});

// The server computes exactly what the unpacking modules compute, so they use nothing a browser may round its own way:
// bytes unpacked a little differently give other names, which no CRC notices
test('the unpacking modules use only arithmetic every browser computes alike', async () => {
    const exact = new Set(['abs', 'ceil', 'clz32', 'floor', 'imul', 'max', 'min', 'round']);
    const modules = ['name-tables.js'];
    for (const module of modules) {
        const source = await readFile(new URL(`../js/${module}`, import.meta.url), 'utf8');
        const code = source.replace(/\/\*[\s\S]*?\*\/|\/\/.*/g, '');
        for (const [, imported] of code.matchAll(/from '\.\/([\w-]+\.js)'/g)) {
            if (!modules.includes(imported)) modules.push(imported);
        }
        const approximated = [...code.matchAll(/\*\*|\bMath\.(\w+)|\b(?:toFixed|toPrecision|Intl|localeCompare)\b/g)]
            .filter(([, name]) => !exact.has(name))
            .map(([found]) => found);
        assert.deepEqual(approximated, [], module);
    }
    assert.ok(modules.includes('table-coder.js') && modules.length >= 5);
});

test('a request tells the version and, a bit each, the blocks whose places the page has', () => {
    assert.deepEqual(numberedRequest('', null, []).params, { numbers: '' });
    // Blocks 0, 1 and 9
    assert.deepEqual(numberedRequest('v1', 'europe', [0, 1, 9]).params, { numbers: 'v1', known: 'europe:AwI' });
});
