// Searching in the browser (#12): owns the engine's worker (js/engine-worker.js) and the data version it has loaded,
// of one region at a time (#258). Every failure leaves the search to the server: the caller catches it and streams
// instead.
import { countBrowserSearch, fetchBrowserData, fetchRideJourney } from './api.js';
import {
    ENGINE_SEARCH_TIMEOUT_MS, engineWaitMs, matchesServer, mayRunEngine, maxJourneyMinutesOf, stationsOfRows,
    timeLimited
} from './engine-rules.js';
import { hasCoordinates } from './map.js';
import { regionsOf, regionToLoad, staleVersionKeys, versionKey } from './region-rules.js';

// The engine's names for the network and the horizon a request without them searches (#280, #274)
const LIVE_MODE = 'live';
const FOUR_WEEKS = '4w';

let worker = null;
// What the worker searches with ({ region, version, engineVersion, today }, named like /api/browser-data, stations: the
// region's stations in the order the engine numbers them, and stationIds: the IDs a search can start from); null until
// it is loaded, while a new one loads, and after a failure
let loaded = null;
let loading = null;
let loadStartedMs = null;
// The place ({ latitude, longitude }, a station or the first view's centre) whose region to load, and how often it
// changed, so a load that ends after a newer place was asked for loads that one's region next
let wantedPlace = null;
let wantedCount = 0;
let staleVersionsForgotten = false;
// After an engine failure this visit searches on the server only
let failed = false;
let nextRequestId = 1;
// Requests sent to the worker and not answered yet: id -> { resolve, reject, onRound }
const pending = new Map();

/**
 * Starts loading the engine and the data of the place's region ({ latitude, longitude }, a station or a view's
 * centre; without one the last place asked for) in the background, if this browser may search on its own and that
 * region isn't loaded or loading yet. Called once the first view or a linked station is known, so the first view
 * keeps the bandwidth, and before and after each search, which loads the start's region and retries a load that
 * failed (e.g. while the server built its files).
 */
export function startBrowserEngine(place = null) {
    forgetStaleVersions();
    if (failed || !mayRunEngine(thisBrowser())) return;
    if (place) {
        if (place.id != null && loaded?.stationIds.has(place.id)) return;
        wantedPlace = place;
        wantedCount++;
    }
    if (loading) return;
    const loadsCount = wantedCount;
    loadStartedMs = Date.now();
    loading = loadData(wantedPlace)
        .catch(error => console.warn('The browser engine did not load, searching on the server:', error))
        .finally(() => {
            loading = null;
            if (wantedCount !== loadsCount) startBrowserEngine();
        });
}

/**
 * Whether a search from the station can run in the browser: true once the engine holds its region, waiting for a
 * running load until engineWaitMs says the server should answer instead (the load goes on for later searches). A
 * station of another region starts that region's load.
 */
export async function waitForBrowserEngine(station) {
    startBrowserEngine(station);
    if (loading) {
        const waitMs = engineWaitMs(loadStartedMs, Date.now());
        await Promise.race([loading, new Promise(resolve => setTimeout(resolve, waitMs))]);
    }
    return holdsStation(station.id);
}

/**
 * Whether this browser loaded the current data file of the station's region before, so it is in the HTTP cache (for
 * a year) and loading it needs no download. Fetch's only-if-cached can't tell: WebKit ignores it and downloads the
 * file. If the cache was cleared after all, the search still waits at most until engineWaitMs runs out.
 */
export async function isBrowserDataCached(station) {
    if (failed || !mayRunEngine(thisBrowser())) return false;
    try {
        const { region, version } = regionToLoad(await fetchBrowserData(), station);
        return localStorage.getItem(versionKey(region)) === version;
    } catch {
        return false;
    }
}

/**
 * Searches in the browser and hands each round's new stations to onStations, like the server's stream. Fails if the
 * engine doesn't hold the start's region, if the server's data of that region, engine or today changed since the
 * load (the new ones then load in the background) or the engine fails. The engine searches while the server is asked,
 * but shows nothing before the answer.
 */
export async function searchInBrowser(params, onStations) {
    if (!holdsStation(params.stationId)) throw new Error(`The browser engine holds no region of ${params.stationId}`);
    const { stations } = loaded;
    const startMs = Date.now();
    const matches = checkMatchesServer();
    const showRound = rows => matches.then(() => onStations(stationsOfRows(rows, stations)), () => {});
    const [{ total }] = await Promise.all([
        callEngine({ type: 'search', options: optionsOf(params) }, showRound, ENGINE_SEARCH_TIMEOUT_MS), matches]);
    countBrowserSearch(params).catch(error => console.warn('Could not count the browser search:', error));
    return { total, calculationTimeMs: Date.now() - startMs };
}

/** A station's journey for a browser search: the engine's rides of its path, built into legs by the server. */
export async function fetchBrowserJourney(params, stationId) {
    // Another region may have loaded since the search: its file has neither the start nor the rides
    if (!holdsStation(params.stationId)) throw new Error(`The browser engine holds no region of ${params.stationId}`);
    const { version } = loaded;
    // Searches again if another search ran since, so it gets the same limit
    const rides = await callEngine({ type: 'rides', options: optionsOf(params), stationId }, undefined,
        ENGINE_SEARCH_TIMEOUT_MS);
    return fetchRideJourney({
        version,
        minTransferMinutes: params.minTransferMinutes,
        maxTransferMinutes: params.maxTransferMinutes,
        mode: params.mode,
        horizon: params.horizon,
        rides
    });
}

function thisBrowser() {
    return {
        mobile: navigator.userAgentData?.mobile ?? false,
        finePointer: matchMedia('(pointer: fine)').matches,
        deviceMemoryGb: navigator.deviceMemory,
        hasWorker: typeof Worker !== 'undefined',
        hasWebAssembly: typeof WebAssembly !== 'undefined'
    };
}

/** Loads the region of the place, unless the engine holds its current data already. */
async function loadData(place) {
    const server = await fetchBrowserData();
    const region = regionToLoad(server, place);
    const wanted = serverRegion(server, region);
    if (loaded?.region === region.region && matchesServer(loaded, wanted)) return;
    if (!worker) worker = startWorker();
    // The worker holds one region: searches go to the server while it replaces the one it had
    loaded = null;
    const { engineVersion, threads } = await callEngine({ type: 'load', path: region.path, today: server.today });
    const candidate = { region: region.region, version: region.version, engineVersion, today: server.today };
    if (!matchesServer(candidate, wanted)) {
        // The page holds another engine than the server names (a deploy since it loaded): a new worker fetches it
        stopWorker();
        throw new Error(`The browser engine ${engineVersion} is not the server's ${server.engineVersion}`);
    }
    const stations = await callEngine({ type: 'stations' }, undefined, ENGINE_SEARCH_TIMEOUT_MS);
    const startIds = stations.filter(s => hasCoordinates(s.latitude, s.longitude)).map(s => s.stopId);
    loaded = { ...candidate, stations, stationIds: new Set(startIds) };
    rememberLoadedVersion(region.region, region.version);
    console.log('Searches now run in the browser, region', region.region, 'data version', region.version, 'threads',
        threads);
}

async function checkMatchesServer() {
    const server = await fetchBrowserData();
    const region = regionsOf(server).find(listed => listed.region === loaded.region);
    if (region && matchesServer(loaded, serverRegion(server, region))) return;
    if (loaded.engineVersion !== server.engineVersion) stopWorker();
    loaded = null;
    startBrowserEngine();
    throw new Error(`The server now searches with data ${region?.version} of ${region?.region}, `
        + `engine ${server.engineVersion}, today ${server.today}`);
}

/** What the server searches a region with, named like the loaded data. */
function serverRegion(server, region) {
    return { version: region.version, engineVersion: server.engineVersion, today: server.today };
}

/** Whether the loaded region has the station: a start the engine doesn't have would find nothing. */
function holdsStation(stationId) {
    return loaded?.stationIds.has(stationId) ?? false;
}

// Storage can be blocked (private windows); the next link then simply searches on the server
function rememberLoadedVersion(region, version) {
    try {
        localStorage.setItem(versionKey(region), version);
    } catch (error) {
        console.warn('Could not note the loaded data version:', error);
    }
}

/**
 * Once per page: removes the stored data versions of regions the server no longer lists, and the one from before
 * regions, whether or not this browser may run the engine. Not while the server builds its files (HTTP 404).
 */
function forgetStaleVersions() {
    if (staleVersionsForgotten) return;
    staleVersionsForgotten = true;
    fetchBrowserData()
        .then(server => {
            staleVersionKeys(Object.keys(localStorage), regionsOf(server))
                .forEach(key => localStorage.removeItem(key));
        })
        .catch(error => console.warn('Kept the stored data versions:', error));
}

function optionsOf(params) {
    return {
        stationId: params.stationId,
        maxTransfers: params.maxTransfers,
        minTransferMinutes: params.minTransferMinutes,
        maxTransferMinutes: params.maxTransferMinutes,
        mode: params.mode ?? LIVE_MODE,
        horizon: params.horizon ?? FOUR_WEEKS,
        maxJourneyMinutes: maxJourneyMinutesOf(params)
    };
}

function startWorker() {
    const started = new Worker(new URL('./engine-worker.js', import.meta.url), { type: 'module' });
    started.onmessage = onWorkerMessage;
    // The engine failed to load (not built, no WebAssembly) or the worker crashed, e.g. out of memory
    started.onerror = event => giveUp(new Error(event.message || 'The browser engine stopped'));
    return started;
}

/**
 * An engine failure (out of memory, an error in the search, no answer within timeoutMs) gives the rest of the visit
 * to the server; a worker stopped on purpose (stopWorker) is no failure. Without timeoutMs it waits as long as it
 * takes: a load's download depends on the connection.
 */
async function callEngine(request, onRound = () => {}, timeoutMs = null) {
    const caller = worker;
    if (!caller) throw new Error('The browser engine is not running');
    const id = nextRequestId++;
    const answer = new Promise((resolve, reject) => {
        pending.set(id, { resolve, reject, onRound });
        caller.postMessage({ ...request, id });
    });
    try {
        return await (timeoutMs === null ? answer
            : timeLimited(answer, timeoutMs, `The browser engine did not answer within ${timeoutMs} ms`));
    } catch (error) {
        if (worker === caller) giveUp(error);
        throw error;
    }
}

function onWorkerMessage({ data }) {
    const request = pending.get(data.id);
    if (!request) return;
    if (data.type === 'round') {
        request.onRound(data.rows);
        return;
    }
    pending.delete(data.id);
    if (data.type === 'done') {
        request.resolve(data.result);
    } else {
        request.reject(new Error(data.message));
    }
}

function giveUp(error) {
    if (failed) return;
    console.warn('Searches stay on the server:', error);
    failed = true;
    loaded = null;
    stopWorker();
}

function stopWorker() {
    worker?.terminate();
    worker = null;
    pending.forEach(request => request.reject(new Error('The browser engine was stopped')));
    pending.clear();
}
