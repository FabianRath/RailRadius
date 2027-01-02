// Checks the base map's joining and hole check (#479, scripts/base-tiles/) on tile files made here.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { after, test } from 'node:test';
import zlib from 'node:zlib';
import { boxesOf, readAreas } from '../base-tiles/areas.mjs';
import { findHoles } from '../base-tiles/check.mjs';
import { join, segmentsOf } from '../base-tiles/join.mjs';
import { Archive, BROTLI, tileId, tileOf, Writer, zoomStart } from '../base-tiles/pmtiles.mjs';
import { CELLS, square, vectorTile } from './mvt-fixture.mjs';

const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'base-tiles-'));
after(() => fs.rmSync(dir, { recursive: true, force: true }));

const sea = vectorTile([{ kind: 'ocean', rings: [square(0, 0, CELLS)] }]);
// Water in the western half: the two western quarters are sea
const coast = vectorTile([{ kind: 'ocean', rings: [[[0, 0], [32, 0], [32, CELLS], [0, CELLS]]] }]);
// A sea with an island over the whole north-western quarter
const island = vectorTile([{ kind: 'ocean', rings: [square(0, 0, CELLS), square(0, 0, 32)] }]);
const land = vectorTile([{ kind: 'river', rings: [square(4, 4, 2)] }], 'river_pond');

/** A tile file as the builds have it (gzip) or as the joined one (brotli) of [z, x, y, tile]. */
function tileFile(name, tiles, pack = zlib.gzipSync) {
    const file = path.join(dir, name);
    const writer = new Writer(file);
    for (const [id, bytes] of tiles.map(([z, x, y, bytes]) => [tileId(z, x, y), bytes]).sort((a, b) => a[0] - b[0])) {
        writer.add(id, 1, writer.store(pack(bytes)));
    }
    writer.finish({ minZoom: 0, maxZoom: 14, bounds: [-180, -85, 180, 85], metadata: {} });
    return file;
}

/** Every tile of a zoom level, but those `without` says. */
function level(zoom, bytes, without = () => false) {
    const tiles = [];
    for (let x = 0; x < 2 ** zoom; x++) {
        for (let y = 0; y < 2 ** zoom; y++) if (!without(x, y)) tiles.push([zoom, x, y, bytes]);
    }
    return tiles;
}

function holesIn(tiles, maxZoom, bounds) {
    const archive = new Archive(tileFile('holes.pmtiles', tiles, zlib.brotliCompressSync));
    try {
        return findHoles(archive, maxZoom, bounds);
    } finally {
        archive.close();
    }
}

test('tile IDs follow the specification and the tiles below one tile are one run', () => {
    assert.deepEqual([[0, 0, 0], [1, 0, 0], [1, 0, 1], [1, 1, 1], [1, 1, 0]].map(t => tileId(...t)), [0, 1, 2, 3, 4]);
    for (const [z, x, y] of [[6, 63, 35], [6, 0, 0], [3, 5, 2]]) {
        const cell = tileId(z, x, y) - zoomStart(z);
        for (let id = zoomStart(z + 2) + cell * 16; id < zoomStart(z + 2) + (cell + 1) * 16; id++) {
            const [childZoom, childX, childY] = tileOf(id);
            assert.deepEqual([childZoom, childX >> 2, childY >> 2], [z + 2, x, y]);
            assert.equal(tileId(childZoom, childX, childY), id);
        }
    }
});

test('an index too large for one directory is read back through leaf directories', () => {
    const file = path.join(dir, 'many.pmtiles');
    const writer = new Writer(file);
    const start = zoomStart(9);
    // Every other tile, so that no two make one run
    for (let i = 0; i < 60_000; i++) writer.add(start + 2 * i, 1, writer.store(Buffer.from(`tile ${i}`)));
    writer.finish({ minZoom: 9, maxZoom: 9, bounds: [-180, -85, 180, 85], metadata: {} });

    const archive = new Archive(file);
    assert.ok(archive.leavesBytes > 0);
    assert.equal(archive.compression, BROTLI);
    assert.equal(archive.entryCount, 60_000);
    assert.equal(archive.read(archive.find(start + 2 * 54_321)).toString(), 'tile 54321');
    assert.equal(archive.find(start + 2 * 54_321 + 1), null);
    assert.equal([...archive.entries()].length, 60_000);
    assert.deepEqual([...archive.entries(start + 8191, start + 8195)].map(e => e.id - start), [8192, 8194]);
    archive.close();
});

test('a tile missing where the tile above has sea is a hole', () => {
    const holes = holesIn([[0, 0, 0, sea], ...level(1, sea, (x, y) => x === 1 && y === 0)], 1);
    assert.deepEqual(holes, { count: 1, first: ['1/1/0'] });
});

test('a tile missing on land, or on an island of the sea, is no hole', () => {
    assert.equal(holesIn([[0, 0, 0, land]], 3).count, 0);
    assert.equal(holesIn([[0, 0, 0, island], ...level(1, sea, (x, y) => x === 0 && y === 0)], 1).count, 0);
});

test('only the quarters of a coast that hold sea have to be there', () => {
    assert.deepEqual(holesIn([[0, 0, 0, coast]], 1).first.sort(), ['1/0/0', '1/0/1']);
});

test('a whole sea missing several levels down is found', () => {
    const tiles = [[0, 0, 0, sea], ...level(1, sea), ...level(2, sea, x => x >= 2)];
    assert.equal(holesIn(tiles, 2).count, 8);
    // All levels below the coarsest, and one tile's whole family
    assert.ok(holesIn([[0, 0, 0, sea]], 4).count >= 4);
    const family = [[0, 0, 0, sea], ...level(1, sea), ...level(2, sea, (x, y) => x < 2 && y < 2)];
    assert.deepEqual(holesIn(family, 2).first.sort(), ['2/0/0', '2/0/1', '2/1/0', '2/1/1']);
});

test('within bounds only the tiles that reach into them count', () => {
    assert.deepEqual(holesIn([[0, 0, 0, sea]], 1, [-180, -86, 0, 86]).first.sort(), ['1/0/0', '1/0/1']);
    // Bounds a little inside one tile, as an area's are: that tile still has to be there
    assert.deepEqual(holesIn([[0, 0, 0, sea]], 1, [-179.9, 0.1, -0.1, 85]).first, ['1/0/0']);
});

test('the areas of the world hold every tile of zoom 6 once', () => {
    assert.ok(readAreas('scripts/base-tiles/areas.txt').length > 10);
    const file = path.join(dir, 'areas.txt');
    fs.writeFileSync(file, 'west 0 31 0 63\neast 33 63 0 63\n');
    assert.throws(() => readAreas(file), /No area holds tile 6\/32\/0/);
    fs.writeFileSync(file, 'west 0 32 0 63\neast 32 63 0 63\n');
    assert.throws(() => readAreas(file), /Tile 6\/32\/0 is in west and east/);
});

// Florence lost its rank: it lies just east of an area's edge at 11.25°, Natural Earth's point of it just west
test('an area reads what lies up to 50 km beyond its tiles, but for the end of the world', () => {
    const fiftyKilometers = 50_000 / 40_075_017 * 360;
    const [west, south, east, north] = boxesOf({ x0: 34, x1: 63, y0: 21, y1: 27 }).tiles;

    assert.ok(west <= 11.25 - fiftyKilometers && south <= 21.9432 - fiftyKilometers && north >= 52.4828 + fiftyKilometers);
    assert.equal(east, 180);
});

test('each tile below zoom 6 comes from the area of its zoom 6 tile', () => {
    const areas = [{ x0: 0, x1: 31, y0: 0, y1: 63, archive: 'west' }, { x0: 32, x1: 63, y0: 0, y1: 63, archive: 'east' }];
    const segments = segmentsOf('low', areas, 7);
    const of = (z, x, y) => segments.find(s => tileId(z, x, y) >= s.from && tileId(z, x, y) < s.to).archive;
    assert.deepEqual([of(5, 31, 3), of(6, 31, 3), of(6, 32, 3), of(7, 63, 100), of(7, 64, 100)],
        ['low', 'west', 'east', 'west', 'east']);
    assert.equal(segments.reduce((sum, s) => sum + s.to - s.from, 0), zoomStart(8));
});

/** A world to zoom 6, all sea, in two areas. */
function world(eastTiles = x => x >= 32) {
    const folder = fs.mkdtempSync(path.join(dir, 'world-'));
    const low = tileFile('low.pmtiles', [0, 1, 2, 3, 4, 5].flatMap(zoom => level(zoom, sea)));
    fs.renameSync(tileFile('west.pmtiles', level(6, sea, x => x >= 32)), path.join(folder, 'west.pmtiles'));
    fs.renameSync(tileFile('east.pmtiles', level(6, sea, x => !eastTiles(x))), path.join(folder, 'east.pmtiles'));
    const file = path.join(folder, 'areas.txt');
    fs.writeFileSync(file, 'west 0 31 0 63\neast 32 63 0 63\n');
    return { low, areas: { file, folder }, out: path.join(folder, 'world.pmtiles') };
}

test('the builds are joined into one file with brotli tiles, the same tile stored once', async () => {
    const { low, areas, out } = world();
    await join(out, low, { areas, maxZoom: 6, inputs: ['planet.base.osm.pbf'] });

    const joined = new Archive(out);
    assert.equal(joined.compression, BROTLI);
    assert.equal(joined.tiles, zoomStart(7));
    assert.equal(joined.contents, 1);
    assert.deepEqual(zlib.brotliDecompressSync(joined.read(joined.find(tileId(6, 40, 7)))), Buffer.from(sea));
    joined.close();
    assert.deepEqual(JSON.parse(fs.readFileSync(`${out}.build.json`)).inputs, ['planet.base.osm.pbf']);
});

test('an area that is not built stops the joining and its tiles are named', async () => {
    const { low, areas, out } = world();
    fs.rmSync(path.join(areas.folder, 'east.pmtiles'));
    await assert.rejects(join(out, low, { areas, maxZoom: 6 }), /east is not built.*6\/32\.\.63\/0\.\.63/s);
    assert.ok(!fs.existsSync(out));
});

test('an area that lost sea tiles keeps the file from being put in place', async () => {
    const { low, areas, out } = world(x => x >= 40);
    await assert.rejects(join(out, low, { areas, maxZoom: 6 }), /512 tiles of the sea are missing, such as 6\/3/);
    assert.ok(!fs.existsSync(out));
});

test('run as a program it takes a part of the world, as the dev area is joined', () => {
    const low = tileFile('dev.pmtiles', [[0, 0, 0, land]]);
    const out = path.join(dir, 'dev-joined.pmtiles');
    execFileSync(process.execPath, ['scripts/base-tiles/join.mjs', out, low, '--max-zoom', '3', '--bounds', '9,45,23,50',
        '--inputs', 'austria.osm.pbf,hungary.osm.pbf'], { stdio: 'pipe' });

    const joined = new Archive(out);
    assert.deepEqual(joined.bounds, [9, 45, 23, 50]);
    assert.equal(joined.maxZoom, 3);
    joined.close();
    assert.deepEqual(JSON.parse(fs.readFileSync(`${out}.build.json`)).inputs, ['austria.osm.pbf', 'hungary.osm.pbf']);
});
