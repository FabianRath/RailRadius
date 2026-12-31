import { fetchJourney, fetchTimetableEnd, openReachabilityStream } from './api.js';
import { labelsWith } from './station-labels.js';
import { stationsOfEvent } from './stream-rules.js';
import { mainStation, startStations } from './city-rules.js';
import { fitToPoints, setStartStations } from './map.js';
import { addReachableStations, clearReachableStations } from './map-stations.js';
import { checkQuery, readQuery } from './query-form.js';
import { hasTimes, HORIZONS, requestParamsOf } from './query.js';
import { timetableEndText, timetableToday } from './running-days.js';
import { clearStatus, fmtChanges, hasCoordinates, showStatus } from './util.js';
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

// stopId -> station as sent by the stream: position, transfers and duration, without the journey
const results = new Map();
// Finished queries by cacheKey(), so repeating one skips the search: { replay, inBrowser }. replay() gives the
// stations again (a browser search keeps only the engine's numbers, 16 bytes each); inBrowser: who searched (#12)
const localResultsCache = new Map();
// The shown query, replaced whole by the next one: { params, query, start, inBrowser, journeys }, inBrowser whether
// the browser searched it, journeys its stations' journeys fetched so far (stopId -> station)
let shown = null;
// The running search, in the browser or on the server: { cancel() }
let activeSearch = null;
// Until the first round's stations arrive, the overlay shows elapsed time
let elapsedTimer = null;
// Resolves once no search runs
let settled = Promise.resolve();
let settle = () => {};
const ELAPSED_TICK_MS = 1000;
let onResultsChange = () => {};
let sheetCover = () => 0;

/**
 * getSelectedStation resolves to the station the form names (id, latitude, longitude, …) or null; resultsChanged
 * receives the shown query's stations by stop id each time they change, also while its search still runs. It is the
 * live map: read it, don't keep a copy of it per call, as a search with full data streams tens of thousands of stations.
 * coveredPx gives how far a bottom sheet covers the map, which the view after a search keeps clear of.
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
    return results.get(stopId) ?? (shown && startStations(shown.start).find(station => station.id === stopId));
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

async function fetchShownJourney({ params, start, inBrowser }, stopId) {
    if (inBrowser) {
        try {
            return await fetchBrowserJourney(start, params, stopId);
        } catch (error) {
            console.warn('Journey of the browser search failed, asking the server:', error);
        }
    }
    return fetchJourney({ ...params, targetId: stopId });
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
    shown = { params, query, start: station, inBrowser: false, journeys: new Map() };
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

function streamResults(station, params, key) {
    const labels = labelsWith(mainStation(station).id);
    const stream = openReachabilityStream(labels?.version ? { ...params, labels: labels.version } : params);
    activeSearch = { cancel: () => stream.close() };

    stream.addEventListener('stations', e => addRoundStations(stationsOfEvent(JSON.parse(e.data), labels?.stations)));

    stream.addEventListener('done', e => {
        finishSearch(key, JSON.parse(e.data), false);
        startBrowserEngine(station);
    });

    // Fires for the backend's own 'error' event (its reason in e.data) and for a lost connection (no data)
    stream.addEventListener('error', async e => {
        console.error('SSE error:', e, e.data);
        endSearch();
        showPartialCount();
        openSearchForm();
        const asked = shown;
        // Another search may have started while the server's health was asked
        if (await isUpdatingTimetables() || shown !== asked) return;
        showStatus('error', e.data
            ? t('status.searchFailed', { reason: refusalText(JSON.parse(e.data)) })
            : t('status.backendUnreachable'));
    });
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
