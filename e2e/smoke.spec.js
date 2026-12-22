// Smoke test of the page on the mini profile's made-up stations (#308): what the DOM-free unit tests in
// frontend/test/ can't reach, i.e. the modules that touch the page, the stream over HTTP, the engine's worker and
// MapLibre. Alpha Central reaches Beta City with one change (backend/src/test/resources/gtfs-mini/README.md).
import { expect, test } from '@playwright/test';

const START_NAME = 'Alpha Central';
const START_ID = 'alpha:A1';
const DESTINATION = 'Beta City';
const STREAM_PATH = '/api/reachability/stream';
const BROWSER_SEARCH_PATH = '/api/browser-searches';

/** Records which way the page searched: the server's stream, or the browser engine, which reports each search. */
function watchSearches(page) {
    const seen = { stream: 0, browser: 0 };
    page.on('request', request => {
        const path = new URL(request.url()).pathname;
        if (path === STREAM_PATH) seen.stream++;
        if (path === BROWSER_SEARCH_PATH) seen.browser++;
    });
    return seen;
}

/** Opens the page and waits until it listens: main.js wires the form once the map has loaded and shows its buttons. */
async function openPage(page, path = '/') {
    await page.goto(path);
    await expect(page.locator('#themeToggle')).toBeVisible();
}

async function searchFromStart(page) {
    await page.locator('#searchInput').fill(START_NAME);
    await page.locator(`#stationResults .station-item[data-id="${START_ID}"]`).click();
    await page.locator('#transferInput').fill('2');
    await page.locator('#calculateBtn').click();
}

async function expectStationsReached(page) {
    await expect(page.locator('#reachableCount')).toHaveText(/^[1-9]\d*$/);
    await expect(page.locator('#resultsSection')).toBeEnabled();
}

async function openJourneyToDestination(page) {
    await page.locator('#resultsSection').click();
    await page.locator('#resultListRows .result-row', { hasText: DESTINATION }).click();
    await expect(page.locator('#stationDetailsBody .journey-dest')).toContainText(DESTINATION);
    await expect(page.locator('#stationDetailsBody .train-badge').first()).toBeVisible();
}

test('a search streamed by the server lists its stations and opens a journey', async ({ page }) => {
    // Without the engine's data the page searches on the server
    await page.route('**/api/browser-data**', route => route.abort());
    const seen = watchSearches(page);
    await openPage(page);

    await searchFromStart(page);
    await expectStationsReached(page);
    await openJourneyToDestination(page);

    expect(seen.stream).toBeGreaterThan(0);
    expect(seen.browser).toBe(0);
});

test('a search in the browser engine lists its stations and opens a journey', async ({ page }) => {
    const seen = watchSearches(page);
    await openPage(page);

    await searchFromStart(page);
    await expectStationsReached(page);
    await openJourneyToDestination(page);

    expect(seen.browser).toBeGreaterThan(0);
    expect(seen.stream).toBe(0);
});

test('the theme and the language switch, and the search survives the reload', async ({ page }) => {
    await openPage(page);
    await searchFromStart(page);
    await expectStationsReached(page);

    const html = page.locator('html');
    const theme = await html.getAttribute('data-theme');
    await page.locator('#themeToggle').click();
    await expect(html).not.toHaveAttribute('data-theme', theme);

    await page.locator('#languageToggle').click();
    await page.locator('#languageOptions .language-option[lang="de"]').click();
    await expect(html).toHaveAttribute('lang', 'de');
    await expect(page.locator('#calculateBtn .btn-go')).toHaveText('Los');
    await expect(page).toHaveURL(new RegExp(`from=${START_ID}`));
    await expectStationsReached(page);
});

test('a deep link runs its search', async ({ page }) => {
    await openPage(page, `/?from=${START_ID}&transfers=2`);

    await expect(page.locator('#searchInput')).toHaveValue(new RegExp(START_NAME));
    await expect(page.locator('#transferInput')).toHaveValue('2');
    await expectStationsReached(page);
    await openJourneyToDestination(page);
});
