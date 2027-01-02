// What the specs share: the mini profile's stations (backend/src/test/resources/gtfs-mini/README.md) and the steps
// of a visit.
import { expect } from '@playwright/test';

export const START_NAME = 'Alpha Central';
export const START_ID = 'alpha:A1';
export const DESTINATION = 'Beta City';
export const STREAM_PATH = '/api/reachability/stations';
export const JOURNEY_URL = '**/api/reachability/journey**';
// Without its answer there is no map
export const BASE_MAP_URL = '**/tiles/base/tiles.json';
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
    // In the table, or on a phone on the card
    await expect(page.locator('#stationDetailsBody .train-badge:visible').first()).toBeVisible();
}

/**
 * Keeps the page's map in window.testMap, taken at its next fit (a journey picked from the list), so a test can find
 * stations on it without the app exposing anything.
 */
export async function watchMap(page) {
    await page.evaluate(async () => {
        const url = performance.getEntriesByType('resource').map(entry => entry.name)
            .find(name => name.endsWith('/maplibre-gl.mjs'));
        const { Map } = await import(url);
        const fitBounds = Map.prototype.fitBounds;
        Map.prototype.fitBounds = function (...args) {
            window.testMap = this;
            return fitBounds.apply(this, args);
        };
    });
}

/** Where the station lies, asked by name: the list knows one the server sent by number (#481) by a key, not its ID. */
export async function placeOf(page, name) {
    return (await (await page.request.get('/api/station-labels')).json()).find(station => station.name === name);
}

/** Where the station's drawn dot lies on the screen, once the map has come to rest with it; key: its dot's. */
export async function dotPosition(page, name, key) {
    const station = await placeOf(page, name);
    const find = () => page.evaluate(({ lngLat, id }) => {
        const map = window.testMap;
        const point = map.project(lngLat);
        const drawn = !map.isMoving() && map.queryRenderedFeatures(point).some(feature =>
            feature.layer.type === 'circle' && feature.properties.stopId === id
                && feature.layer.paint['circle-opacity'] !== 0);
        const box = map.getCanvas().getBoundingClientRect();
        return drawn ? { x: box.left + point.x, y: box.top + point.y } : null;
    }, { lngLat: [station.longitude, station.latitude], id: key });
    await expect.poll(find).not.toBeNull();
    return find();
}
