// The browser engine (#12) in a Web Worker, so a search never blocks the map. Each request is { id, type, ... };
// it answers { id, type: 'round', rows } per round of a search (the engine's rows of numbers, handed over without a
// copy; their stations are the ones a load answers, as JSON), then { id, type: 'done', result } or
// { id, type: 'failed', message, download }. It holds one region's timetable at a time (#258): a load replaces the one
// before. Each of the engine's helper threads comes as { type: 'helper', port }, on which the helper says that it
// stopped (#473): this worker then waits for it forever.
// Without a built engine (frontend/engine/, scripts/engine.sh) the import fails and the page searches on the server.
import { load } from '../engine/engine.js';
import { contentVersionOf } from './engine-rules.js';

const ENGINE_URL = new URL('../engine/search.wasm', import.meta.url).href;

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

async function loadTimetable({ path, today }) {
    // Side by side: the first load fetches both. A region file comes gzipped with Content-Encoding, so fetch unzips it
    const [file] = await Promise.all([fetchBytes(path),
        engine ? null : (engineLoading ??= loadEngine().finally(() => { engineLoading = null; }))]);
    engine.load(new Int8Array(file), today);
    return { engineVersion, threads, stations: engine.stations() };
}

async function loadEngine() {
    const bytes = await fetchBytes(ENGINE_URL);
    engineVersion = await contentVersionOf(bytes);
    ({ exports: engine, threads } = await load(bytes,
        { watchHelper: port => postMessage({ type: 'helper', port }, [port]) }));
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
