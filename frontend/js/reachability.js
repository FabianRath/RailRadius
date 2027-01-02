import { fetchJourney, fetchTimetableEnd, openReachabilityStream } from './api.js';
import { nameStations, numberedSearch, numberedStations } from './station-labels.js';
import { numberKey } from './name-files.js';
import { mainStation, startStations } from './city-rules.js';
import { fitToPoints, setStartStations } from './map.js';
import { addReachableStations, clearReachableStations } from './map-stations.js';
import { checkQuery, readQuery } from './query-form.js';
import { hasTimes, HORIZONS, requestParamsOf } from './query.js';
import { timetableEndText, timetableToday } from './running-days.js';
import { clearStatus, fmtChanges, hasCoordinates, showStatus } from './util.js';
import { distanceKm } from './region-rules.js';
import { isUpdatingTimetables } from './server-status.js';
import { dismissIntroHint } from './intro-hint.js';
import { writeDeepLink } from './deep-link.js';
import { carry } from './station-carry.js';
import { offerClickHint } from './click-hint.js';
import { awaitStations, foldForStations, openSearchForm } from './search-fold.js';
import { CATALOGUES, fmtNumber, t } from './i18n.js';
import {
    fetchBrowserJourney, isBrowserDataCached, searchInBrowser, startBrowserEngine, waitForBrowserEngine
} from './browser-engine.js';

const calculateBtn = document.getElementById('calculateBtn');
const reachableCount = document.getElementById('reachableCount');
const reachableUnit = document.getElementById('reachableUnit');
const maxTransfersUsed = document.getElementById('maxTransfersUsed');
const loadingOverlay = document.getElementById('loadingOverlay');
const loadingCount = document.getElementById('loadingCount');

// stopId -> station as sent by the stream: position, transfers and duration, without the journey. A station the server
// sends by number (#481) has a key of its own for an ID, and no name until something shows it
const results = new Map();
// Finished queries by cacheKey(), so repeating one skips the search: { replay, inBrowser }. replay() gives the
// stations again (a browser search keeps only the engine's numbers, 16 bytes each); inBrowser: who searched (#12)
const localResultsCache = new Map();
// The shown query, replaced whole by the next one: { params, query, key, start, inBrowser, journeys, aliases, whole },
// inBrowser whether the browser searched it, journeys its stations' journeys fetched so far (stopId -> station),
// aliases the key of each station sent by number that a journey has named the ID of, whole the load of the stations
// sent whole once one of them could not be named
let shown = null;
// The running search, in the browser or on the server: { cancel() }
let activeSearch = null;
// Until the first round's stations arrive, the overlay shows elapsed time
let elapsedTimer = null;
// Resolves once no search runs
let settled = Promise.resolve();
let settle = () => {};
const ELAPSED_TICK_MS = 1000;
// The server no longer has the names files a station's number is of
const HTTP_GONE = 410;
// A station sent whole is the one sent by number this close by: a numbered one's place is off by a metre at most
const SAME_PLACE_KM = 0.005;
let onResultsChange = () => {};
let sheetCover = () => 0;

/**
 * getSelectedStation resolves to the station the form names (id, latitude, longitude, …) or null; resultsChanged
 * receives the shown query's stations by stop id each time they change, also while its search still runs. It is the
 * live map: read it, don't keep a copy of it per call, as a search with full data streams tens of thousands of stations.
 * coveredPx gives how far a phone's card covers the map, which the view after a search keeps clear of.
 */
export function initReachability(getSelectedStation, resultsChanged, coveredPx) {
    onResultsChange = resultsChanged;
    sheetCover = coveredPx;
    calculateBtn.addEventListener('click', async () => {
        if (activeSearch) {
            cancelQuery();
            return;
        }
        const station = await getSelectedStation();
        if (station) calculate(station);
    });
    // Not only once a station is chosen: a name typed before the example station came in is searched too
    calculateBtn.disabled = false;
}

/** Resolves once the running search has ended; at once without one. */
export function searchSettled() {
    return settled;
}

/** A reachable station, or one the search starts at: journeys begin there though the stream never sends it. */
export function getStation(stopId) {
    return results.get(keyOfStop(stopId))
        ?? (shown && startStations(shown.start).find(station => station.id === stopId));
}

/** What the results and the map know the station of this ID by: a station sent by number has a key of its own. */
export function keyOfStop(stopId) {
    return shown?.aliases.get(stopId) ?? stopId;
}

/**
 * Gives the reached stations their names and countries, if they came by number. Where that fails, the server is asked
 * for them whole instead, which replaces the results.
 */
export async function nameReached(stations) {
    const asked = shown;
    try {
        await nameStations(stations);
    } catch (error) {
        console.warn('Station names did not load, asking for the stations whole:', error);
        await replaceAfterSearch(asked);
    }
}

/** replaceByWhole once the search has ended, as its later rounds would add the stations by number again. */
async function replaceAfterSearch(asked) {
    await settled;
    await replaceByWhole(asked);
}

/** Where the shown query starts, undefined before the first search. */
export function shownStart() {
    return shown?.start;
}

/** How far ahead the shown query's trains' days count (#274). */
export function shownHorizon() {
    return shown?.query.horizon ?? HORIZONS.fourWeeks;
}

/** Whether the shown query's stations have journey times: all but the network reach's (#281). */
export function shownWithTimes() {
    return shown === null || hasTimes(shown.query);
}

/** The station with its journey (path, legs, running days), fetched on first use for the shown query. */
export async function getJourney(stopId) {
    // A new query may start while this one loads; the journey stays with the query it was asked for
    const asked = shown;
    let journey = asked.journeys.get(stopId);
    if (!journey) {
        journey = await fetchShownJourney(asked, stopId);
        asked.journeys.set(stopId, journey);
    }
    return journey;
}

async function fetchShownJourney(asked, stopId) {
    const { params, start, inBrowser } = asked;
    const station = results.get(stopId);
    if (station?.number !== undefined) return fetchNumberedJourney(asked, station);
    if (inBrowser) {
        try {
            return await fetchBrowserJourney(start, params, stopId);
        } catch (error) {
            console.warn('Journey of the browser search failed, asking the server:', error);
        }
    }
    return fetchJourney({ ...params, targetId: stopId });
}

/**
 * Asks by number, and keeps which of the path's stations have which key. With the names files of that number gone,
 * two refreshes after the search, it asks for the stations whole and for the journey to the one at the same place.
 */
async function fetchNumberedJourney(asked, { number, version, region, latitude, longitude }) {
    let journey;
    try {
        journey = await fetchJourney({ ...asked.params, targetNumber: number, numbers: version });
    } catch (error) {
        if (error.status !== HTTP_GONE) throw error;
        await replaceAfterSearch(asked);
        const whole = [...results.values()].find(station => station.number === undefined
            && distanceKm(station, { latitude, longitude }) < SAME_PLACE_KM);
        if (!whole) throw error;
        return fetchJourney({ ...asked.params, targetId: whole.stopId });
    }
    journey.pathNumbers.forEach((onPath, i) => {
        if (onPath >= 0) asked.aliases.set(journey.path[i], numberKey(version, region, onPath));
    });
    return journey;
}

/** Replaces the results by the same search's stations sent whole, at once when all have come; once per search. */
async function replaceByWhole(asked) {
    asked.whole ??= collectStations(asked.params).catch(error => {
        asked.whole = null;
        throw error;
    });
    const stations = await asked.whole;
    if (shown !== asked) return;
    // Not clearResults, which would tell that a search started over and close the journey
    results.clear();
    asked.aliases.clear();
    asked.journeys.clear();
    clearReachableStations();
    addResults(stations);
    localResultsCache.set(asked.key, { replay: () => stations, inBrowser: false });
}

/** The stations of a stream without numbers, once it is done. */
function collectStations(params) {
    return new Promise((resolve, reject) => {
        const stream = openReachabilityStream(params);
        const stations = [];
        stream.addEventListener('stations', e => stations.push(...JSON.parse(e.data).others ?? []));
        stream.addEventListener('done', () => {
            stream.close();
            resolve(stations);
        });
        stream.addEventListener('error', () => {
            stream.close();
            reject(new Error('The server did not send the stations'));
        });
    });
}

/** With the day, as a page can stay open for days and the last trains of a timetable may have run since. */
function cacheKey(params) {
    return [...Object.values(params), timetableToday()].join('|');
}

/**
 * Runs a search from the station with the form's query, as the GO button does. Answers whether it ran: an invalid
 * form shows its message instead. A search from a shared link runs as soon as the page opens, so it runs in the
 * browser only if the browser's data is already cached, else on the server at once.
 */
export function calculate(station, fromLink = false) {
    if (!checkQuery()) return false;
    const query = readQuery();
    const params = requestParamsOf(station.id, query);
    const key = cacheKey(params);
    console.log('Reachability query:', key);

    clearStatus();
    dismissIntroHint();
    writeDeepLink(station.id, query);
    carry.chose('search', station.id, mainStation(station).id);
    awaitStations(station, query);
    shown = { params, query, key, start: station, inBrowser: false, journeys: new Map(), aliases: new Map() };
    clearResults();
    setStartStations(startStations(station));
    maxTransfersUsed.textContent = t('board.maxChanges', { changes: fmtChanges(query.maxTransfers) });

    const cached = localResultsCache.get(key);
    if (cached) {
        shown.inBrowser = cached.inBrowser;
        const stations = cached.replay();
        addResults(stations);
        fitToResults(stations);
        if (stations.length === 0) explainNothingFound(shown);
        return true;
    }
    setLoadingState(true);
    reachableCount.textContent = '…';
    runSearch(station, params, key, fromLink, hasTimes(query));
    return true;
}

/**
 * Searches in the browser if its engine holds the station's region or soon will (waitForBrowserEngine), else on the
 * server, which meanwhile loads that region in the background (#258); a browser search that fails is searched again
 * on the server from scratch. The engine searches only with times: the network reach is always the server's (#281).
 */
async function runSearch(station, params, key, fromLink, withTimes) {
    const search = { cancelled: false, cancel() { this.cancelled = true; } };
    activeSearch = search;
    const inBrowser = withTimes && (!fromLink || await isBrowserDataCached(station))
        && await waitForBrowserEngine(station);
    if (search.cancelled) return;
    if (!inBrowser) {
        streamResults(station, params, key);
        return;
    }
    try {
        const info = await searchInBrowser(station, params, stations => {
            if (!search.cancelled) addRoundStations(stations);
        });
        if (search.cancelled) return;
        shown.inBrowser = true;
        finishSearch(key, info, true);
    } catch (error) {
        if (search.cancelled) return;
        console.warn('Browser search failed, searching on the server:', error);
        clearResults();
        streamResults(station, params, key);
    }
}

/**
 * The server's search: its stations come by number (#481) where it has the names files, else whole. They are read in
 * the order of their events; one that can't be read ends the stream and asks for all of them whole.
 */
function streamResults(station, params, key) {
    const asked = shown;
    const numbered = numberedSearch(mainStation(station), hasTimes(asked.query));
    const stream = openReachabilityStream({ ...params, ...numbered.params });
    let stopped = false;
    let reading = Promise.resolve();
    function stop() {
        stopped = true;
        stream.close();
    }
    activeSearch = { cancel: stop };

    async function read(event) {
        const packed = event.packed ? await numberedStations(numbered, event) : [];
        if (!stopped) addRoundStations([...packed, ...event.others ?? []]);
    }

    async function askWhole(error) {
        if (stopped) return;
        console.warn('The stations sent by number could not be read, asking for them whole:', error);
        stop();
        const retry = { cancelled: false, cancel() { this.cancelled = true; } };
        activeSearch = retry;
        try {
            await replaceByWhole(asked);
        } catch (failure) {
            if (!retry.cancelled) showStreamError(failure);
            return;
        }
        if (!retry.cancelled && shown === asked) finishSearch(key, { total: results.size }, false);
    }

    stream.addEventListener('stations', e => {
        reading = reading.then(() => !stopped && read(JSON.parse(e.data))).catch(askWhole);
    });

    stream.addEventListener('done', e => {
        // Now, or the browser connects again
        stream.close();
        reading.then(() => {
            if (stopped) return;
            finishSearch(key, JSON.parse(e.data), false);
            startBrowserEngine(station);
        });
    });

    // Fires for the backend's own 'error' event (its reason in e.data) and for a lost connection (no data)
    stream.addEventListener('error', e => {
        stop();
        showStreamError(e);
    });
}

async function showStreamError(error) {
    console.error('SSE error:', error, error.data);
    endSearch();
    showPartialCount();
    openSearchForm();
    const asked = shown;
    // Another search may have started while the server's health was asked
    if (await isUpdatingTimetables() || shown !== asked) return;
    showStatus('error', error.data
        ? t('status.searchFailed', { reason: refusalText(JSON.parse(error.data)) })
        : t('status.backendUnreachable'));
}

/** The error event's reason in the interface language; one this page doesn't know yet in the server's words. */
function refusalText({ reason, message, waitSeconds }) {
    const key = `refusal.${reason}`;
    return Object.hasOwn(CATALOGUES.en, key) ? t(key, { waitSeconds }) : message;
}

function addRoundStations(stations) {
    addResults(stations);
    loadingCount.textContent = t('loading.found', { count: results.size });
}

function finishSearch(key, info, inBrowser) {
    endSearch();
    showCount(info.total);
    const all = [...results.values()];
    localResultsCache.set(key, { replay: info.replay ?? (() => all), inBrowser });
    // Fit once at the end, so the view doesn't jump with every round of the search
    fitToResults(all);
    if (info.total > 0) {
        offerClickHint();
    } else {
        // A browser search that failed may have folded the form before the server found nothing
        openSearchForm();
        explainNothingFound(shown);
    }
    console.log('Search done:', info.total, 'stations in', `${info.calculationTimeMs}ms`,
        inBrowser ? '(in the browser)' : '(on the server)');
}

/** Says so if nothing was found because the start's trains have all run (#401), not because of the form's limits. */
async function explainNothingFound(asked) {
    try {
        const end = await fetchTimetableEnd(asked.start.id, asked.params.mode);
        // Another search may have started meanwhile
        if (end.lastDay && shown === asked) showStatus('info', timetableEndText(end));
    } catch (error) {
        console.warn('Timetable end lookup failed:', error);
    }
}

function addResults(stations) {
    stations.forEach(s => results.set(s.stopId, s));
    addReachableStations(stations);
    showCount(results.size);
    onResultsChange(results);
    // Before the view is fitted, so that it fits the room the folded form leaves
    foldForStations(results.size);
}

function clearResults() {
    results.clear();
    clearReachableStations();
    onResultsChange(results);
}

function fitToResults(stations) {
    // The start too, so a search that reaches nothing still shows where it started
    const points = [...startStations(shown.start), ...stations]
        .filter(s => hasCoordinates(s.latitude, s.longitude))
        .map(s => [s.longitude, s.latitude]);
    fitToPoints(points, { bottom: sheetCover() });
}

function endSearch() {
    activeSearch?.cancel();
    activeSearch = null;
    setLoadingState(false);
}

function cancelQuery() {
    endSearch();
    const found = results.size;
    showPartialCount();
    showStatus('info', found > 0 ? t('status.cancelledPartial', { count: found }) : t('status.cancelled'));
}

function showCount(count) {
    reachableCount.textContent = fmtNumber(count);
    reachableUnit.textContent = t('board.stations', { count });
}

/** After a search that did not finish: what it found, or a dash, as finding nothing would look like its answer. */
function showPartialCount() {
    if (results.size > 0) showCount(results.size);
    else reachableCount.textContent = '—';
}

function setLoadingState(active) {
    calculateBtn.classList.toggle('btn-loading', active);
    loadingOverlay.classList.toggle('visible', active);
    clearInterval(elapsedTimer);
    elapsedTimer = null;
    if (!active) {
        settle();
        return;
    }
    settled = new Promise(resolve => { settle = resolve; });
    startElapsedTimer();
}

function startElapsedTimer() {
    const startMs = Date.now();
    loadingCount.textContent = t('loading.elapsed', { seconds: 0 });
    elapsedTimer = setInterval(() => {
        if (results.size > 0) return;
        const elapsedSeconds = Math.floor((Date.now() - startMs) / 1000);
        loadingCount.textContent = t('loading.elapsed', { seconds: elapsedSeconds });
    }, ELAPSED_TICK_MS);
}
