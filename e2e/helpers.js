// What the specs share: the mini profile's stations (backend/src/test/resources/gtfs-mini/README.md) and the steps
// of a visit.
import { expect, test as base } from '@playwright/test';

export const START_NAME = 'Alpha Central';
export const START_ID = 'alpha:A1';
export const DESTINATION = 'Beta City';
export const STREAM_PATH = '/api/reachability/stations';
export const JOURNEY_URL = '**/api/reachability/journey**';
const BROWSER_SEARCH_PATH = '/api/browser-searches';
const BASEMAP_URL = 'https://tiles.openfreemap.org/**';
// On a busy machine the map needs longer than expect's 5 s, and a retried test still fails the run
const MAP_LOAD_TIMEOUT_MS = 15_000;

/** Playwright's test, with each basemap file fetched once per run instead of by every test's fresh context. */
export const test = base.extend({
    basemapFiles: [async ({}, use) => use(new Map()), { scope: 'worker' }],
    context: async ({ context, basemapFiles }, use) => {
        await context.route(BASEMAP_URL, async route => {
            const url = route.request().url();
            try {
                let file = basemapFiles.get(url);
                if (!file) {
                    const response = await route.fetch();
                    file = { status: response.status(), headers: response.headers(), body: await response.body() };
                    if (response.ok()) basemapFiles.set(url, file);
                }
                await route.fulfill(file);
            } catch {
                // The test ended with the file on its way, or the tile host failed: the page does without it
                await route.abort().catch(() => {});
            }
        });
        await use(context);
    }
});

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

/** Opens the page and waits until it listens: main.js wires the form once the map has loaded and shows its buttons. */
export async function openPage(page, path = '/') {
    await page.goto(path);
    await expect(page.locator('#themeToggle')).toBeVisible({ timeout: MAP_LOAD_TIMEOUT_MS });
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
        await route.continue();
    }, options);
    return async () => {
        const answered = page.waitForResponse(url);
        release();
        await (await answered).finished();
    };
}

/** Resolves once the engine holds a region, so that the searches from then on run in the browser. Ask before opening. */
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
