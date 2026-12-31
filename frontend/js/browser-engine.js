// Searching in the browser (#12): owns the engine's worker (js/engine-worker.js) and the data version it has loaded,
// of one region at a time (#258). Every failure leaves the search to the server: the caller catches it and streams
// instead.
import { askBrowserData, countBrowserSearch, fetchBrowserData, fetchRideJourney } from './api.js';
import {
    ENGINE_SEARCH_TIMEOUT_MS, PACKED_LOAD_TIMEOUT_MS, UPDATE_TIMEOUT_MS, engineWaitMs, matchesServer, mayRunEngine,
    maxJourneyMinutesOf, stationsOfRows, timeLimited, wantsPackedTimetable
} from './engine-rules.js';
import { mainStation } from './city-rules.js';
import { hasCoordinates, readStored, store } from './util.js';
import { HORIZONS, MODES } from './query.js';
import { regionsOf, regionToLoad, staleVersionKeys, versionKey } from './region-rules.js';
import { forgetKeptTimetables } from './timetable-cache.js';

// Read once: the address changes with the first search
const takesPacked = wantsPackedTimetable(location.search);
let worker = null;
// Once an update or the packed file took too long, this visit loads the kept file or the quick one
let tooSlow = false;
// What the worker searches with ({ region, version, engineVersion, today }, named like /api/browser-data, stations: the
// region's stations in the order the engine numbers them); null until it is loaded, while a new one loads, and after a
// failure
let loaded = null;
let loading = null;
let loadStartedMs = null;
// Each loaded file's station list, kept once per engine that numbered it: cached searches refer to it, also after
// another region loaded
const stationLists = new Map();
// The place ({ latitude, longitude }, a station or the first view's centre) whose region to load, and how often it
// changed, so a load that ends after a newer place was asked for loads that one's region next
let wantedPlace = null;
let wantedCount = 0;
let staleVersionsForgotten = false;
// After an engine failure this visit searches on the server only
let failed = false;
let nextRequestId = 1;
// Requests sent to the worker and not answered yet: id -> { resolve, reject, onNews }, which takes what the worker
// says before its answer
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
        if (place.id != null && holdsStart(place)) return;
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

/** Resolves once the engine loads nothing: it holds its data, or the server searches. */
export async function engineSettled() {
    while (loading) await loading;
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
    return holdsStart(station);
}

/**
 * Whether this browser loaded the current data of the station's region before, so it keeps it (timetable-cache) or,
 * where storage is refused, has its file in the HTTP cache, and loading it needs no download. Fetch's only-if-cached
 * can't tell the latter: WebKit ignores it and downloads the file. If both were cleared after all, the search still
 * waits at most until engineWaitMs runs out.
 */
export async function isBrowserDataCached(station) {
    if (failed || !mayRunEngine(thisBrowser())) return false;
    try {
        const { region, version } = regionToLoad(await fetchBrowserData(), station);
        return readStored(versionKey(region)) === version;
    } catch {
        return false;
    }
}

/**
 * Searches in the browser from the start (a station or a city) and hands each round's new stations to onStations, like
 * the server's stream, and answers { total, calculationTimeMs, replay }: replay() makes all of them again from the
 * engine's numbers. Fails if the engine doesn't hold the start's region, if the server's data of that region, engine or
 * today changed since the load (the new ones then load in the background) or the engine fails. The engine searches while
 * the server is asked, but shows nothing before the answer.
 */
export async function searchInBrowser(start, params, onStations) {
    if (!holdsStart(start)) throw new Error(`The browser engine holds no region of ${params.stationId}`);
    const { stations } = loaded;
    const startMs = Date.now();
    const matches = checkMatchesServer();
    const rounds = [];
    const showRound = rows => {
        rounds.push(rows);
        matches.then(() => onStations(stationsOfRows(rows, stations)), () => {});
    };
    const [{ total }] = await Promise.all([
        callEngine({ type: 'search', options: optionsOf(params) }, ({ rows }) => showRound(rows),
            ENGINE_SEARCH_TIMEOUT_MS), matches]);
    countBrowserSearch(params).catch(error => console.warn('Could not count the browser search:', error));
    const replay = () => rounds.flatMap(rows => stationsOfRows(rows, stations));
    return { total, calculationTimeMs: Date.now() - startMs, replay };
}

/** A station's journey for a browser search: the engine's rides of its path, built into legs by the server. */
export async function fetchBrowserJourney(start, params, stationId) {
    // Another region may have loaded since the search: its file has neither the start nor the rides
    if (!holdsStart(start)) throw new Error(`The browser engine holds no region of ${params.stationId}`);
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

/**
 * The worker's answer to a load of the region. An update that is not loaded and applied in time (a slow line, a slow
 * processor, a worker that died without saying so), or a load that takes the packed timetable and is not done in time,
 * is given up with its worker: the kept or quick file is loaded from then on.
 */
async function loadInWorker(region, today) {
    const ways = { update: !tooSlow, packed: takesPacked && !tooSlow };
    const request = { type: 'load', region, today, ways };
    let timer;
    let expire;
    const overdue = new Promise((resolve, reject) => { expire = reject; });
    const limit = ms => {
        clearTimeout(timer);
        if (ms) timer = setTimeout(() => expire(Object.assign(
            new Error(`The timetable did not load within ${ms} ms`), { overdue: true })), ms);
    };
    // The packed file's limit counts for its whole load, its update included
    if (ways.packed) limit(PACKED_LOAD_TIMEOUT_MS);
    try {
        const load = callEngine(request, message => {
            if (!ways.packed) limit(message.on && UPDATE_TIMEOUT_MS);
        });
        return await Promise.race([load, overdue]);
    } catch (error) {
        if (!error.overdue) throw error;
        console.warn(error.message);
        tooSlow = true;
        stopWorker();
        worker = startWorker();
        return loadInWorker(region, today);
    } finally {
        clearTimeout(timer);
    }
}

/** Loads the region of the place, unless the engine holds its current data already. */
async function loadData(place) {
    const server = await fetchBrowserData();
    const region = regionToLoad(server, place);
    if (loaded?.region === region.region && matchesServer(loaded, region, server)) return;
    if (!worker) worker = startWorker();
    // The worker holds one region: searches go to the server while it replaces the one it had
    loaded = null;
    const answer = await loadInWorker(region, server.today);
    const { engineVersion, threads, how } = answer;
    if (engineVersion !== server.engineVersion) {
        // The page holds another engine than the server names (a deploy since it loaded): a new worker fetches it
        stopWorker();
        throw new Error(`The browser engine ${engineVersion} is not the server's ${server.engineVersion}`);
    }
    const listKey = `${region.path} ${engineVersion}`;
    const stations = stationLists.get(listKey) ?? JSON.parse(answer.stations);
    stationLists.set(listKey, stations);
    loaded = { region: region.region, version: region.version, engineVersion, today: server.today, stations };
    // For isBrowserDataCached; with storage blocked the next link simply searches on the server
    store(versionKey(region.region), region.version);
    console.log('Searches now run in the browser, region', region.region, 'data version', region.version, 'threads',
        threads, ...how ? [`from the ${how} file`] : []);
}

async function checkMatchesServer() {
    const server = await askBrowserData();
    const region = regionsOf(server).find(listed => listed.region === loaded.region);
    if (region && matchesServer(loaded, region, server)) return;
    if (loaded.engineVersion !== server.engineVersion) stopWorker();
    loaded = null;
    startBrowserEngine();
    throw new Error(`The server now searches with data ${region?.version} of ${region?.region}, `
        + `engine ${server.engineVersion}, today ${server.today}`);
}

/**
 * Whether the loaded region has the start: one the engine doesn't have would find nothing. A city's stations are all of
 * one region.
 */
function holdsStart(start) {
    const { id } = mainStation(start);
    return loaded?.stations.some(s => s.stopId === id && hasCoordinates(s.latitude, s.longitude)) ?? false;
}

/**
 * Once per page: removes the stored data versions and kept timetables of regions the server no longer lists, and the
 * version from before regions, whether or not this browser may run the engine. Not while the server builds its files
 * (HTTP 404).
 */
function forgetStaleVersions() {
    if (staleVersionsForgotten) return;
    staleVersionsForgotten = true;
    fetchBrowserData()
        .then(server => {
            staleVersionKeys(Object.keys(localStorage), regionsOf(server))
                .forEach(key => localStorage.removeItem(key));
            return forgetKeptTimetables(regionsOf(server));
        })
        .catch(error => console.warn('Kept the stored data versions:', error));
}

function optionsOf(params) {
    return {
        stationId: params.stationId,
        maxTransfers: params.maxTransfers,
        minTransferMinutes: params.minTransferMinutes,
        maxTransferMinutes: params.maxTransferMinutes,
        mode: params.mode ?? MODES.live,
        horizon: params.horizon ?? HORIZONS.fourWeeks,
        maxJourneyMinutes: maxJourneyMinutesOf(params)
    };
}

function startWorker() {
    const started = new Worker(new URL('./engine-worker.js', import.meta.url), { type: 'module' });
    started.onmessage = event => {
        if (event.data.type === 'helper') watchHelper(started, event.data.port);
        else onWorkerMessage(event);
    };
    // The engine failed to load (not built, no WebAssembly) or the worker crashed, e.g. out of memory
    started.onerror = event => giveUp(new Error(event.message || 'The browser engine stopped'));
    return started;
}

/**
 * An engine failure (out of memory, an error in the search, a helper that stopped, no answer within timeoutMs) gives
 * the rest of the visit to the server; a worker stopped on purpose (stopWorker) is no failure, nor is a download that
 * failed. Without timeoutMs it waits as long as it takes: a load's download depends on the connection.
 */
async function callEngine(request, onNews = () => {}, timeoutMs = null) {
    const caller = worker;
    if (!caller) throw new Error('The browser engine is not running');
    const id = nextRequestId++;
    const answer = new Promise((resolve, reject) => {
        pending.set(id, { resolve, reject, onNews });
        caller.postMessage({ ...request, id });
    });
    try {
        return await (timeoutMs === null ? answer
            : timeLimited(answer, timeoutMs, `The browser engine did not answer within ${timeoutMs} ms`));
    } catch (error) {
        if (worker === caller && !error.download) giveUp(error);
        throw error;
    }
}

/** Gives up as soon as a helper of the worker stops, as its engine would wait for that helper forever (#473). */
function watchHelper(ofWorker, port) {
    port.onmessage = ({ data }) => {
        if (worker === ofWorker) giveUp(new Error(`A helper of the browser engine stopped: ${data}`));
    };
}

function onWorkerMessage({ data }) {
    const request = pending.get(data.id);
    if (!request) return;
    if (data.type === 'round' || data.type === 'updating') {
        request.onNews(data);
        return;
    }
    pending.delete(data.id);
    if (data.type === 'done') {
        request.resolve(data.result);
    } else {
        request.reject(Object.assign(new Error(data.message), { download: data.download }));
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
