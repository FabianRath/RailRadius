// The browser engine (#12) in a Web Worker, so a search never blocks the map. Each request is { id, type, ... };
// it answers { id, type: 'round', rows } per round of a search (the engine's rows of numbers, handed over without a
// copy; their stations are the ones a load answers, as JSON), then { id, type: 'done', result } or
// { id, type: 'failed', message, download }. It holds one region's timetable at a time (#258): a load replaces the one
// before. Each of the engine's helper threads comes as { type: 'helper', port }, on which the helper says that it
// stopped (#473): this worker then waits for it forever.
// A load may name the packed file of the region too (#486), which the engine's unpacker makes the timetable of; where
// that fails in any way, the region's quick file is taken.
// Without a built engine (frontend/engine/, scripts/engine.sh) the import fails and the page searches on the server.
import { load, unpack } from '../engine/engine.js';
import { contentVersionOf, versionOfPath } from './engine-rules.js';

const ENGINE_URL = new URL('../engine/search.wasm', import.meta.url).href;
const UNPACKER_URL = new URL('../engine/unpack.wasm', import.meta.url).href;

let engine = null;
// The content version of the engine's bytes, so the page can check it is the one the server names
let engineVersion = null;
let threads = 1;
// The load of the engine under way: a second one must not start beside it
let engineLoading = null;

self.onmessage = async ({ data }) => {
    try {
        postMessage({ id: data.id, type: 'done', result: await handle(data) });
    } catch (error) {
        postMessage({ id: data.id, type: 'failed', message: String(error), download: error.download === true });
    }
};

async function handle(request) {
    switch (request.type) {
        case 'load': return loadTimetable(request);
        case 'search': return search(request);
        case 'rides': return rides(request);
        default: throw new Error(`Unknown request ${request.type}`);
    }
}

async function loadTimetable({ path, packedPath, today }) {
    // Side by side: the first load fetches both
    const [{ file, packed }] = await Promise.all([fetchTimetable(path, packedPath),
        engine ? null : (engineLoading ??= loadEngine().finally(() => { engineLoading = null; }))]);
    if (packed) engine.loadUnpacked(file, today);
    else engine.load(file, today);
    return { engineVersion, threads, packed, stations: engine.stations() };
}

/**
 * The region's timetable file, and whether it came packed. A region file comes gzipped or in Brotli with
 * Content-Encoding, so fetch unzips it.
 */
async function fetchTimetable(path, packedPath) {
    if (packedPath) {
        try {
            return { file: await fetchUnpacked(packedPath), packed: true };
        } catch (error) {
            console.warn('The packed timetable did not unpack, loading the quick file:', error);
        }
    }
    return { file: new Uint8Array(await fetchBytes(path)), packed: false };
}

async function fetchUnpacked(path) {
    const [unpacker, packed] = await Promise.all([fetchBytes(UNPACKER_URL), fetchBytes(path)]);
    // Before unpacking: damaged bytes may keep the unpacker going for ever
    if (await contentVersionOf(packed) !== versionOfPath(path)) throw new Error('The packed file is damaged');
    return unpack(unpacker, new Uint8Array(packed), { watchHelper });
}

/** The page watches each helper, as this worker can't tell that one stopped while it waits for it. */
function watchHelper(port) {
    postMessage({ type: 'helper', port }, [port]);
}

async function loadEngine() {
    const bytes = await fetchBytes(ENGINE_URL);
    engineVersion = await contentVersionOf(bytes);
    ({ exports: engine, threads } = await load(bytes, { watchHelper }));
}

/** A failure is marked as the download's: the engine is fine, and a later load asks again. */
async function fetchBytes(url) {
    try {
        const response = await fetch(url);
        if (!response.ok) throw new Error(`HTTP ${response.status} for ${url}`);
        return await response.arrayBuffer();
    } catch (error) {
        throw Object.assign(error, { download: true });
    }
}

function search({ id, options }) {
    return { total: runSearch(options, rows => postMessage({ id, type: 'round', rows }, [rows.buffer])) };
}

/**
 * The rides of the path the search shows for the station. The engine searches again only if another search ran since.
 */
function rides({ options, stationId }) {
    runSearch(options, () => {});
    return JSON.parse(engine.rides(stationId));
}

function runSearch(options, onRound) {
    const { stationId, maxTransfers, minTransferMinutes, maxTransferMinutes, mode, horizon, maxJourneyMinutes } =
        options;
    return engine.search(stationId, maxTransfers, minTransferMinutes, maxTransferMinutes, mode, horizon,
        maxJourneyMinutes, onRound);
}
