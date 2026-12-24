// Smoke test of the page on the mini profile's made-up stations (#308): what the DOM-free unit tests in
// frontend/test/ can't reach, i.e. the modules that touch the page, the stream over HTTP, the engine's worker and
// MapLibre. Alpha Central reaches Beta City with one change (backend/src/test/resources/gtfs-mini/README.md).
import { expect, test } from '@playwright/test';

const START_NAME = 'Alpha Central';
const START_ID = 'alpha:A1';
const DESTINATION = 'Beta City';
const STREAM_PATH = '/api/reachability/stream';
const BROWSER_SEARCH_PATH = '/api/browser-searches';
const JOURNEY_URL = '**/api/reachability/journey**';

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

/** Without the engine's data the page searches on the server. */
async function searchOnServer(page) {
    await page.route('**/api/browser-data**', route => route.abort());
}

test('a search streamed by the server lists its stations and opens a journey', async ({ page }) => {
    await searchOnServer(page);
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

test('a search the browser engine has outdated data for goes to the server', async ({ page }) => {
    const engineLoaded = page.waitForEvent('console', message => message.text().startsWith('Searches now run'));
    const seen = watchSearches(page);
    await openPage(page);
    await engineLoaded;
    // The engine is ready, but the server has loaded new data since: its search fails
    await page.route('**/api/browser-data', async route => {
        const response = await route.fetch();
        await route.fulfill({ response, json: { ...await response.json(), today: '2000-01-01' } });
    });

    await searchFromStart(page);
    await expectStationsReached(page);
    await openJourneyToDestination(page);

    expect(seen.stream).toBeGreaterThan(0);
    expect(seen.browser).toBe(0);
});

test('a journey warns of missing common days, estimated trains and round trips', async ({ page }) => {
    await searchOnServer(page);
    await page.route(JOURNEY_URL, async route => {
        const response = await route.fetch();
        const journey = await response.json();
        const trains = journey.legs.filter(leg => leg.type === 'TRAIN');
        // The mini trains run every day and so have no days to list
        const runningDays = { weekdays: [], dayCount: 1, dates: ['2030-01-01'], lastDate: '2030-01-01' };
        trains.forEach(train => { train.runningDays = runningDays; });
        trains[0].daysEstimated = true;
        trains.at(-1).breaksCommonDay = true;
        await route.fulfill({ response, json: { ...journey, hasCommonDay: false, roundTripStation: 'Loop Town' } });
    });
    await openPage(page);

    await searchFromStart(page);
    await expectStationsReached(page);
    await openJourneyToDestination(page);

    const details = page.locator('#stationDetailsBody');
    await expect(details.locator('.journey-note', { hasText: 'No day on which all these trains run' })).toBeVisible();
    await expect(details.locator('.journey-note', { hasText: 'only with estimated timetables' })).toBeVisible();
    await expect(details.locator('.journey-note', { hasText: 'Loop Town' })).toBeVisible();
    await expect(details.locator('.estimated-badge')).toHaveCount(1);
    await expect(details.locator('.journey-train-days.is-breaking')).toHaveCount(1);
});

test('a visitor over the search limit reads how long to wait', async ({ page }) => {
    await searchOnServer(page);
    const refusal = { reason: 'TOO_MANY_SEARCHES', message: 'Too many searches', waitSeconds: 42 };
    await page.route(`**${STREAM_PATH}**`, route => route.fulfill({
        contentType: 'text/event-stream',
        body: `event:error\ndata:${JSON.stringify(refusal)}\n\n`
    }));
    await openPage(page);

    await searchFromStart(page);

    await expect(page.locator('#statusMessage')).toContainText('try again in 42 s');
});
