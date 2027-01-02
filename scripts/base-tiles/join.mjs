// Joins the base map's builds (#479) into one PMTiles file with brotli tiles: the world's low zoom levels from one
// build, the deeper ones area by area (areas.txt), each tile from the area that holds its zoom 6 tile. Before the file
// gets its name it is checked: every area is there, no tile of the sea is missing (check.mjs), and tiles read back
// from it are the builds' own. It reads and writes as it goes, so that its memory does not grow with the tiles.
// Usage: node join.mjs <out.pmtiles> <build.pmtiles> [--areas <areas.txt> <folder of <name>.pmtiles>]
//        [--max-zoom n] [--bounds west,south,east,north] [--inputs <name>,...]
// --inputs: what the file was built from, for its build info beside it (#156).
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { isMainThread, parentPort, Worker, workerData } from 'node:worker_threads';
import zlib from 'node:zlib';
import { AREA_ZOOM, boxesOf, MAX_LATITUDE, readAreas } from './areas.mjs';
import { findHoles } from './check.mjs';
import { Archive, tileOf, Writer, zoomStart } from './pmtiles.mjs';

const FULL_ZOOM = 14;
const THREADS = 2;
const BATCH_TILES = 2000;
const BATCHES_AHEAD = 4;
// The same tiles, such as open sea, come from every area: stored once. Only small ones are worth remembering
const SHARED_BYTES = 200;
const SHARED_LIMIT = 200_000;
const READ_BACK = 2000;
// On small tiles level 5 is within 0.2 % of level 11 and dozens of times as fast; a window no larger than needed, as
// setting up the standard one of 4 MB takes longer than packing a small tile
const LARGE_BYTES = 16_000;
const WORLD = [-180, -MAX_LATITUDE, 180, MAX_LATITUDE];
// The layers of BaseMapTiles.java; a label's attributes are its names, in English and where another in German
const LAYERS = ['water', 'river_pond', 'waterway', 'glacier', 'ice_shelf', 'state', 'country', 'country_sea', 'city',
    'city_large', 'country_minor', 'country_major'];
const LABELS = new Set(['city', 'city_large', 'country_minor', 'country_major']);
const METADATA = {
    name: 'RailRadius base map',
    format: 'pbf',
    attribution: '<a href="https://www.openmaptiles.org/" target="_blank">&copy; OpenMapTiles</a> '
        + '<a href="https://www.openstreetmap.org/copyright" target="_blank">&copy; OpenStreetMap contributors</a>',
    vector_layers: LAYERS.map(id => ({ id, fields: LABELS.has(id) ? { name: 'String', 'name:de': 'String' } : {} })),
};

function pack(gzipped) {
    const tile = zlib.gunzipSync(gzipped);
    const large = tile.length > LARGE_BYTES;
    return new Uint8Array(zlib.brotliCompressSync(tile, { params: {
        [zlib.constants.BROTLI_PARAM_QUALITY]: large ? 11 : 5,
        [zlib.constants.BROTLI_PARAM_LGWIN]: large ? 22 : 16,
        [zlib.constants.BROTLI_PARAM_SIZE_HINT]: tile.length,
    } }));
}

/** Which build holds which tiles: { from, to, archive }, by rising tile ID, all of them up to maxZoom. */
export function segmentsOf(low, areas, maxZoom) {
    if (!areas) return [{ from: 0, to: zoomStart(maxZoom + 1), archive: low }];
    const segments = [{ from: 0, to: zoomStart(AREA_ZOOM), archive: low }];
    // The area of each zoom 6 tile, in the order of their IDs: the tiles below one of them are one run at every level
    const owners = Array.from({ length: 4 ** AREA_ZOOM }, (_, cell) => {
        const [, x, y] = tileOf(zoomStart(AREA_ZOOM) + cell);
        return areas.find(a => x >= a.x0 && x <= a.x1 && y >= a.y0 && y <= a.y1).archive;
    });
    for (let zoom = AREA_ZOOM; zoom <= maxZoom; zoom++) {
        const tiles = 4 ** (zoom - AREA_ZOOM);
        owners.forEach((archive, cell) => {
            const from = zoomStart(zoom) + cell * tiles;
            const last = segments.at(-1);
            if (last.archive === archive && last.to === from) last.to += tiles;
            else segments.push({ from, to: from + tiles, archive });
        });
    }
    return segments;
}

/** A tile whose stored gzip bytes say that it holds nothing. */
const isEmpty = gzipped => gzipped.readUInt32LE(gzipped.length - 4) === 0;

async function writeJoined(output, segments, maxZoom, bounds) {
    const writer = new Writer(output);
    // A worker answers its batches in the order it got them
    const workers = Array.from({ length: THREADS }, () => {
        const thread = new Worker(new URL(import.meta.url), { workerData: 'pack' });
        const waiting = [];
        thread.on('message', packed => waiting.shift()(packed));
        thread.on('error', error => { throw error; });
        return { thread, waiting };
    });
    const shared = new Map();
    const sample = [];
    const queue = [];
    let batch = { tiles: [], fresh: [] };
    let sent = 0;
    let seen = 0;
    let zoomDone = 0;
    let random = 1;

    const writeNext = async () => {
        const { tiles, answer } = queue.shift();
        const packed = await answer;
        for (const { id, run, place, fresh } of tiles) {
            if (fresh !== undefined) place.at = writer.store(Buffer.from(packed[fresh]));
            while (id >= zoomStart(zoomDone + 1)) console.log(`Joined zoom ${zoomDone++}: ${writer.tiles} tiles`);
            writer.add(id, run, place.at);
        }
    };
    const send = async () => {
        const worker = workers[sent++ % THREADS];
        const answer = new Promise(resolve => worker.waiting.push(resolve));
        queue.push({ tiles: batch.tiles, answer });
        worker.thread.postMessage(batch.fresh);
        batch = { tiles: [], fresh: [] };
        if (queue.length >= BATCHES_AHEAD * THREADS) await writeNext();
    };

    for (const { from, to, archive } of segments) {
        for (const entry of archive.entries(from, to)) {
            const bytes = archive.read(entry);
            if (isEmpty(bytes)) continue;
            // A tile of this entry to read back at the end, each of them with the same chance
            random = random * 48271 % 2147483647;
            const slot = seen < READ_BACK ? seen : random % (seen + 1);
            if (slot < READ_BACK) sample[slot] = { id: entry.id + entry.run - 1, archive };
            seen++;
            const key = bytes.length <= SHARED_BYTES ? bytes.toString('latin1') : null;
            let place = key && shared.get(key);
            const tile = { id: entry.id, run: entry.run };
            if (!place) {
                place = { at: null };
                if (key && shared.size < SHARED_LIMIT) shared.set(key, place);
                tile.fresh = batch.fresh.push(new Uint8Array(bytes)) - 1;
            }
            tile.place = place;
            batch.tiles.push(tile);
            if (batch.tiles.length === BATCH_TILES) await send();
        }
    }
    await send();
    while (queue.length) await writeNext();
    while (zoomDone <= maxZoom) console.log(`Joined zoom ${zoomDone++}: ${writer.tiles} tiles`);
    await Promise.all(workers.map(worker => worker.thread.terminate()));
    writer.finish({ minZoom: 0, maxZoom, bounds, metadata: METADATA });
    console.log(`Written: ${writer.tiles} tiles, ${writer.entryCount} entries, ${writer.contents} stored tiles, `
        + `${writer.dataBytes} bytes of tiles`);
    return sample;
}

function readBack(output, sample) {
    for (const { id, archive } of sample) {
        const entry = output.find(id);
        const wanted = zlib.gunzipSync(archive.read(archive.find(id)));
        if (!entry || !zlib.brotliDecompressSync(output.read(entry)).equals(wanted)) {
            throw new Error(`Tile ${tileOf(id).join('/')} read back from the joined file is not that of ${archive.path}`);
        }
    }
    console.log(`Read back: ${sample.length} tiles are the builds' own`);
}

function missingAreaText(area) {
    const { name, x0, x1, y0, y1 } = area;
    return `Area ${name} is not built: the tiles of zoom ${AREA_ZOOM} to ${FULL_ZOOM} under `
        + `${AREA_ZOOM}/${x0}..${x1}/${y0}..${y1} are missing (west,south,east,north ${boxesOf(area).tiles.join(',')})`;
}

/**
 * Joins and checks, then puts the file in place. areas: { file, folder } for the world, else null and `low` holds all
 * zoom levels up to maxZoom.
 */
export async function join(output, low, { areas = null, maxZoom = FULL_ZOOM, bounds = WORLD, inputs = [] } = {}) {
    const list = areas && readAreas(areas.file).map(area => ({ ...area,
        path: path.join(areas.folder, `${area.name}.pmtiles`) }));
    const missing = (list ?? []).filter(area => !fs.existsSync(area.path));
    if (missing.length) throw new Error(missing.map(missingAreaText).join('\n'));
    const lowArchive = new Archive(low);
    const archives = list?.map(area => ({ ...area, archive: new Archive(area.path) }));
    const part = `${output}.part`;
    const sample = await writeJoined(part, segmentsOf(lowArchive, archives, maxZoom), maxZoom, bounds);

    const joined = new Archive(part);
    readBack(joined, sample);
    console.log('Looking for holes');
    const holes = findHoles(joined, maxZoom, bounds === WORLD ? null : bounds);
    if (holes.count) {
        throw new Error(`${holes.count} tiles of the sea are missing, such as ${holes.first.join(' ')}. `
            + `The file is left as ${part}`);
    }
    console.log('No holes: every tile is there or lies on land without anything to draw');
    for (const archive of [joined, lowArchive, ...(archives ?? []).map(a => a.archive)]) archive.close();
    fs.renameSync(part, output);
    // After the move, so build info never describes a file that is not in place
    await writeBuildInfo(output, inputs);
}

/** As the backend's BuildInfo.java writes it, the hash that of the file. */
async function writeBuildInfo(file, inputs) {
    const hash = createHash('sha256');
    for await (const chunk of fs.createReadStream(file)) hash.update(chunk);
    const info = { builtAt: new Date().toISOString(), sourceHash: hash.digest('hex'), inputs };
    fs.writeFileSync(`${file}.build.json`, `${JSON.stringify(info, null, 2)}\n`);
}

function argumentsOf(args) {
    const [output, low, ...rest] = args;
    const options = {};
    while (rest.length) {
        const name = rest.shift();
        if (name === '--areas') options.areas = { file: rest.shift(), folder: rest.shift() };
        else if (name === '--max-zoom') options.maxZoom = Number(rest.shift());
        else if (name === '--bounds') options.bounds = rest.shift().split(',').map(Number);
        else if (name === '--inputs') options.inputs = rest.shift().split(',');
        else throw new Error(`Unknown argument ${name}`);
    }
    return [output, low, options];
}

if (!isMainThread) {
    if (workerData === 'pack') parentPort.on('message', tiles => parentPort.postMessage(tiles.map(pack)));
} else if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
    try {
        await join(...argumentsOf(process.argv.slice(2)));
    } catch (error) {
        console.error(error.message);
        process.exit(1);
    }
}
