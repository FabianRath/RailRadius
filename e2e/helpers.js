// What the specs share: the mini profile's stations (backend/src/test/resources/gtfs-mini/README.md) and the steps
// of a visit.
import { expect } from '@playwright/test';

export const START_NAME = 'Alpha Central';
export const START_ID = 'alpha:A1';
export const DESTINATION = 'Beta City';
export const STREAM_PATH = '/api/reachability/stations';
export const JOURNEY_URL = '**/api/reachability/journey**';
export const MAP_HOST = 'https://tiles.openfreemap.org';
const BROWSER_SEARCH_PATH = '/api/browser-searches';
// On a busy machine the map needs longer than expect's 5 s, and a retried test still fails the run
const MAP_LOAD_TIMEOUT_MS = 15_000;

/** Records which way the page searched: the server's stream, or the browser engine, which reports each search. */
export function watchSearches(page) {
    const seen = { stream: 0, browser: 0 };
    page.on('request', request => {
        const path = new URL(request.url()).pathname;
        if (path === STREAM_PATH) seen.stream++;
        if (path === BROWSER_SEARCH_PATH) seen.browser++;
    });
    return seen;
}

/** Waits until the map is there. */
export async function expectMap(page) {
    await expect(page.locator('#mapLoading')).toBeHidden({ timeout: MAP_LOAD_TIMEOUT_MS });
    await expect(page.locator('.maplibregl-ctrl-zoom-in')).toBeVisible();
}

/** Opens the page and waits for its map. */
export async function openPage(page, path = '/') {
    await page.goto(path);
    await expectMap(page);
}

/** Opens the page and waits until its form listens, which it does before the map is there: Go is enabled by then. */
export async function openForm(page, path = '/') {
    await page.goto(path);
    await expect(page.locator('#calculateBtn')).toBeEnabled();
}

/** Without the engine's data the page searches on the server. */
export async function searchOnServer(page) {
    await page.route('**/api/browser-data**', route => route.abort());
}

/**
 * Holds the matching request back (options as page.route's); the answered function sends it on and waits until the
 * page has its answer.
 */
export async function holdBack(page, url, options) {
    let release;
    const released = new Promise(resolve => { release = resolve; });
    await page.route(url, async route => {
        await released;
        // To a route asked for before this one, else to the server
        await route.fallback();
    }, options);
    return async () => {
        const answered = page.waitForResponse(url);
        release();
        await (await answered).finished();
    };
}

/** Resolves once the engine holds a region, so that searches from then on run in the browser. Ask before opening. */
export function engineLoaded(page) {
    return page.waitForEvent('console', message => message.text().startsWith('Searches now run'));
}

export async function pickStart(page) {
    await page.locator('#searchInput').fill(START_NAME);
    await page.locator(`#stationResults .station-item[data-id="${START_ID}"]`).click();
}

export async function searchFromStart(page) {
    await pickStart(page);
    await page.locator('#transferInput').fill('2');
    await page.locator('#calculateBtn').click();
}

export async function expectStationsReached(page) {
    await expect(page.locator('#reachableCount')).toHaveText(/^[1-9]\d*$/);
    await expect(page.locator('#resultsSection')).toBeEnabled();
}

export async function openJourneyToDestination(page) {
    await page.locator('#resultsSection').click();
    await page.locator('#resultListRows .result-row', { hasText: DESTINATION }).click();
    await expect(page.locator('#stationDetailsBody .journey-dest')).toContainText(DESTINATION);
    await expect(page.locator('#stationDetailsBody .train-badge').first()).toBeVisible();
}

// As much of the map host's style as asks for its tiles, its fonts and, for the cities' icon, its sprite
const MAP_STYLE = {
    version: 8,
    sprite: `${MAP_HOST}/sprites/ofm_f384/ofm`,
    glyphs: `${MAP_HOST}/fonts/{fontstack}/{range}.pbf`,
    sources: { openmaptiles: { type: 'vector', url: `${MAP_HOST}/planet` } },
    layers: [
        { id: 'background', type: 'background' },
        { id: 'water', type: 'fill', source: 'openmaptiles', 'source-layer': 'water' },
        { id: 'place_city', type: 'symbol', source: 'openmaptiles', 'source-layer': 'place',
            layout: { 'icon-image': 'circle-11', 'text-field': ['get', 'name'] } }
    ]
};
const MAP_FILES = {
    '/styles/dark': MAP_STYLE,
    '/planet': { tiles: [`${MAP_HOST}/planet/{z}/{x}/{y}.pbf`], minzoom: 0, maxzoom: 14 }
};

/**
 * Answers the map host from here, with empty tiles, so that nothing is asked of it; answers the list of the paths
 * asked for, which grows with the requests.
 */
export async function answerMapHost(page) {
    const asked = [];
    await page.context().route(`${MAP_HOST}/**`, route => {
        const path = new URL(route.request().url()).pathname;
        asked.push(path);
        const file = MAP_FILES[path];
        return route.fulfill(file ? { json: file } : { body: '' });
    });
    return asked;
}
