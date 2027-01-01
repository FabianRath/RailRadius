import { API_BASE } from './config.js';

const SEARCH_LIMIT = 50;
const HTTP_NO_CONTENT = 204;
const HTTP_NOT_FOUND = 404;
const HTTP_CONFLICT = 409;
// In an ETag, which also says how the answer was compressed
const CONTENT_VERSION = /[0-9a-f]{16}/;

// Page memory only, not localStorage, where any injected script could read it; a reload logs out
let adminToken = null;
let pendingBrowserData = null;

/** alsoAccepted: a status outside 2xx whose answer the caller reads. */
async function request(path, init = {}, alsoAccepted = null) {
    const response = await fetch(API_BASE + path, init);
    if (!response.ok && response.status !== alsoAccepted) {
        throw Object.assign(new Error(`HTTP ${response.status} for ${path}`), { status: response.status });
    }
    return response;
}

/** The content version an answer's ETag names, null if it names none. */
function versionOf(response) {
    return response.headers.get('ETag')?.match(CONTENT_VERSION)?.[0] ?? null;
}

async function requestJson(path, init = {}) {
    return (await request(path, init)).json();
}

function postJson(body) {
    return { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) };
}

function adminInit(method) {
    return { method, headers: { 'X-Admin-Token': adminToken ?? '' } };
}

function adminJson(path, method = 'GET') {
    return requestJson(path, adminInit(method));
}

export function hasAdminToken() {
    return adminToken !== null;
}

/** Sets the dev token for admin calls (null logs out); it lasts until the page is reloaded. */
export function setAdminToken(token) {
    adminToken = token;
}

/**
 * Starts an admin session, whose cookie lets this browser's searches skip the rate limit (EventSource cannot send
 * the header).
 */
export async function startAdminSession() {
    await request('/api/admin/session', adminInit('POST'));
}

export async function endAdminSession() {
    await request('/api/admin/session', adminInit('DELETE'));
}

export function fetchHealth() {
    return requestJson('/api/health');
}

/** The countries the mode covers (#280); the live network's without one. */
export function fetchCoverage(mode) {
    return requestJson(`/api/coverage${modeParam('?', mode)}`);
}

/** Whether the station's timetable has run out in the mode (#401): { lastDay, country }, both null while it has not. */
export function fetchTimetableEnd(stationId, mode) {
    return requestJson(`/api/stations/${encodeURIComponent(stationId)}/timetable-end${modeParam('?', mode)}`);
}

/** Stations whose name contains the query and that the mode can start from (#280); the live network's without one. */
export function searchStations(query, mode) {
    const params = `q=${encodeURIComponent(query)}&limit=${SEARCH_LIMIT}${modeParam('&', mode)}`;
    return requestJson(`/api/stations/search?${params}`);
}

function modeParam(separator, mode) {
    return mode ? `${separator}mode=${encodeURIComponent(mode)}` : '';
}

/** One station by its canonical stop ID; fails with HTTP 404 if unknown. */
export function fetchStation(stationId) {
    return requestJson(`/api/stations/${encodeURIComponent(stationId)}`);
}

/**
 * The stations of the served graph and the links between them, as graph-page-rules' parseGraph reads them (#466), with
 * the answer's content version.
 */
export async function fetchNetworkGraph() {
    const response = await request('/api/graph');
    return { ...await response.json(), version: versionOf(response) };
}

/** Whether the server has positions of the whole network (#489), without loading them. */
export async function hasGraphLayout() {
    return (await request('/api/graph/layout', { method: 'HEAD' }, HTTP_NOT_FOUND)).ok;
}

/** The positions of the whole network's stations and the version of the graph they belong to. */
export function fetchGraphLayout() {
    return requestJson('/api/graph/layout');
}

/** The landscape's files (#464), each with its path; null while there are none (HTTP 404). */
export async function fetchLandscape() {
    const response = await request('/api/landscape', {}, HTTP_NOT_FOUND);
    return response.status === HTTP_NOT_FOUND ? null : response.json();
}

/** The landscape's heights of one size, as bytes for landscape-page-rules' decodeHeights. */
export async function fetchLandscapeHeights(path) {
    return (await request(path)).arrayBuffer();
}

/** The landscape's stations and tracks, as landscape-page-rules' parseLandscape reads them. */
export function fetchLandscapeStations(path) {
    return requestJson(path);
}

/** Opens the SSE stream; the caller attaches the 'stations', 'done' and 'error' listeners. */
export function openReachabilityStream(params) {
    return new EventSource(`${API_BASE}/api/reachability/stations?${new URLSearchParams(params)}`);
}

/**
 * A set of the server's map tiles, 'base' (#482) or 'rail' (#93), as TileJSON, or null while it has none (HTTP 204) or
 * on any failure.
 */
export async function fetchTiles(set) {
    try {
        const response = await request(`/tiles/${set}/tiles.json`);
        return response.status === HTTP_NO_CONTENT ? null : await response.json();
    } catch (error) {
        console.warn(`The ${set} tiles are unavailable:`, error);
        return null;
    }
}

/**
 * Station ID → its name in the language, for the stations whose name differs there (#205); untimed: of those that only
 * lines without timetable serve (#297).
 */
export function fetchStationNames(language, untimed = false) {
    return requestJson(`/api/station-names?${new URLSearchParams({ lang: language, ...(untimed && { untimed }) })}`);
}

/**
 * The stations the map names ({ id, name, country, latitude, longitude, importance }) of the region as
 * /api/browser-data names it, of every region without one (#108, #258).
 */
export function fetchStationLabels(region = null) {
    return requestJson(region ? `/api/station-labels?${new URLSearchParams({ region })}` : '/api/station-labels');
}

/** One reachable station with its journey; params are the stream's plus targetId, or targetNumber and numbers. */
export function fetchJourney(params) {
    return requestJson(`/api/reachability/journey?${new URLSearchParams(params)}`);
}

/** The version of the files of station names by area (#481), null while the server builds them (HTTP 204). */
export async function fetchNameFiles() {
    const response = await request('/tiles/names/files.json');
    return response.status === HTTP_NO_CONTENT ? null : (await response.json()).names.split('/').at(-2);
}

export function fetchNameJson(path) {
    return requestJson(path);
}

export async function fetchNameBytes(path) {
    return new Uint8Array(await (await request(path)).arrayBuffer());
}

/**
 * The server's browser data files: each region's version, path, size and bounds in regions (#258), Europe's also at
 * the top level, the engine's version and the server's today; fails with HTTP 404 while they are built.
 */
export function askBrowserData() {
    return requestJson('/api/browser-data');
}

/**
 * askBrowserData for the page's start, whose callers come at the same moment and share the request in flight; an
 * answer is never kept. A search's check asks on its own: a request that hangs would stall every later search.
 */
export function fetchBrowserData() {
    pendingBrowserData ??= askBrowserData().finally(() => { pendingBrowserData = null; });
    return pendingBrowserData;
}

/** One reachable station with its journey, from the rides the browser's search found (#11). */
export function fetchRideJourney(request) {
    return requestJson('/api/reachability/ride-journey', postJson(request));
}

/**
 * Tells the server a search ran in the browser, with its request params, so it can count them and their start
 * stations next to its own (#268).
 */
export async function countBrowserSearch(params) {
    await request('/api/browser-searches', postJson(params));
}

export function fetchDebugStatus() {
    return adminJson('/api/admin/debug/status');
}

export function fetchDebugStations() {
    return adminJson('/api/admin/debug/stations');
}

export function setDebugTrigger() {
    return adminJson('/api/admin/debug/trigger', 'POST');
}

export function clearDebugTrigger() {
    return adminJson('/api/admin/debug/trigger', 'DELETE');
}

export function fetchGtfsStats() {
    return adminJson('/api/admin/gtfs-stats');
}

export function fetchCacheStats() {
    return adminJson('/api/admin/cache-stats');
}

export function fetchUsage() {
    return adminJson('/api/admin/usage');
}

/** Reparses every GTFS zip and rewrites the cache; the response only arrives when that is done (minutes). */
export function reloadGtfs() {
    return adminJson('/api/admin/reload-gtfs', 'POST');
}

export function fetchGtfsLoadStatus() {
    return adminJson('/api/admin/gtfs-load-status');
}

export function deleteGtfsCache() {
    return adminJson('/api/admin/gtfs-cache', 'DELETE');
}

export function fetchStationSanity() {
    return adminJson('/api/admin/station-sanity');
}

export function fetchFeeds() {
    return adminJson('/api/admin/feeds');
}

export function fetchFeedStorage() {
    return adminJson('/api/admin/feeds/storage');
}

export function fetchFeedAlerts() {
    return adminJson('/api/admin/feeds/alerts');
}

export function setFeedAlertsEnabled(enabled) {
    return adminJson(`/api/admin/feeds/alerts?enabled=${enabled}`, 'PUT');
}

/** Mails the current alert now, also while alerts are off; answers whether it was sent. */
export function sendTestFeedAlert() {
    return adminJson('/api/admin/feeds/alerts/test', 'POST');
}

export function pauseFeedAlert(source) {
    return adminJson(`/api/admin/feeds/${encodeURIComponent(source)}/alert-pause`, 'PUT');
}

export function resumeFeedAlert(source) {
    return adminJson(`/api/admin/feeds/${encodeURIComponent(source)}/alert-pause`, 'DELETE');
}

/** The result also when nothing was downloaded as a load or another download runs (HTTP 409), which says why. */
export async function downloadFeed(source) {
    const path = `/api/admin/feeds/${encodeURIComponent(source)}/download`;
    return (await request(path, adminInit('POST'), HTTP_CONFLICT)).json();
}
