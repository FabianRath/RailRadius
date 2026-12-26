// Smoke test of the page on the mini profile's made-up stations (#308): what the DOM-free unit tests in
// frontend/test/ can't reach, i.e. the modules that touch the page, the stream over HTTP, the engine's worker and
// MapLibre. Alpha Central reaches Beta City with one change (backend/src/test/resources/gtfs-mini/README.md).
import { expect, test } from '@playwright/test';

const START_NAME = 'Alpha Central';
const START_ID = 'alpha:A1';
const DESTINATION = 'Beta City';
const OTHER_START_NAME = 'Alpha West';
const OTHER_START_ID = 'alpha:A4';
// Chain Junction Hbf and Epsilon Junction, 180 km apart and as well connected
const SHARED_NAME = 'Junction';
const STREAM_PATH = '/api/reachability/stations';
const BROWSER_SEARCH_PATH = '/api/browser-searches';
const JOURNEY_URL = '**/api/reachability/journey**';
const LABELS_URL = '**/api/station-labels**';
const NARROW_PHONE = { width: 360, height: 800 };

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

/** The mini profile has no Krems Bahnhof, Austria's example, so its lookup gets Alpha Central. */
async function answerExampleLookup(page) {
    await page.route('**/api/stations/search?*', route => route.continue({
        url: route.request().url().replace('Krems%20Bahnhof', encodeURIComponent(START_NAME))
    }));
}

/** Holds the matching request back; the answered function sends it on and waits until the page has its answer. */
async function holdBack(page, url) {
    let release;
    const released = new Promise(resolve => { release = resolve; });
    await page.route(url, async route => {
        await released;
        await route.continue();
    });
    return async () => {
        const answered = page.waitForResponse(url);
        release();
        await answered;
    };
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

async function expectNoWiderThanTheScreen(page) {
    expect(await page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(0);
}

async function openJourneyToDestination(page) {
    await page.locator('#resultsSection').click();
    await page.locator('#resultListRows .result-row', { hasText: DESTINATION }).click();
    await expect(page.locator('#stationDetailsBody .journey-dest')).toContainText(DESTINATION);
    await expect(page.locator('#stationDetailsBody .train-badge').first()).toBeVisible();
}

test.describe('in Austria', () => {
    test.use({ timezoneId: 'Europe/Vienna' });

    test('on a first visit, typing after a click replaces the example station', async ({ page }) => {
        await answerExampleLookup(page);
        await openPage(page);
        const field = page.locator('#searchInput');
        await expect(field).toHaveValue(START_NAME);
        await expect(field).toBeFocused();

        await field.click();
        await page.keyboard.type(OTHER_START_NAME);

        await expect(field).toHaveValue(OTHER_START_NAME);
    });

    test('a second click sets the cursor in the example station\'s name', async ({ page }) => {
        await answerExampleLookup(page);
        await openPage(page);
        const field = page.locator('#searchInput');
        await expect(field).toHaveValue(START_NAME);

        await field.click();
        await field.click();

        await expect.poll(() => field.evaluate(input => input.selectionEnd - input.selectionStart)).toBe(0);
    });

    test('a click after Enter picked a station keeps it selected, so typing replaces it', async ({ page }) => {
        await answerExampleLookup(page);
        await openPage(page);
        const field = page.locator('#searchInput');
        await expect(field).toHaveValue(START_NAME);
        // Takes the focus from the field, so the next click brings it back
        await page.locator('#introHintClose').click();
        await field.click();
        await page.keyboard.type(OTHER_START_NAME);
        await field.press('Enter');
        await expect(page.locator('#searchCountry')).not.toBeEmpty();

        await field.click();
        await page.keyboard.type(START_NAME);

        await expect(field).toHaveValue(START_NAME);
    });

    test('Go searches a name typed before the example station came in', async ({ page }) => {
        const answerLookup = await holdBack(page, '**/api/stations/search?q=Krems*');
        await openPage(page);
        await page.locator('#searchInput').click();
        await page.keyboard.type(OTHER_START_NAME);
        await answerLookup();

        await page.locator('#calculateBtn').click();

        await expect(page.locator('#searchInput')).toHaveValue(OTHER_START_NAME);
        await expect(page).toHaveURL(new RegExp(`from=${OTHER_START_ID}`));
        await expectStationsReached(page);
    });
});

test('a name typed before a deep link\'s station came in is not replaced by it', async ({ page }) => {
    const answerLookup = await holdBack(page, `**/api/stations/${encodeURIComponent(START_ID)}`);
    await openPage(page, `/?from=${START_ID}&transfers=2`);
    await page.locator('#searchInput').click();
    await page.keyboard.type(OTHER_START_NAME);
    await answerLookup();

    await page.locator('#calculateBtn').click();

    await expect(page.locator('#searchInput')).toHaveValue(OTHER_START_NAME);
    await expect(page).toHaveURL(new RegExp(`from=${OTHER_START_ID}`));
    await expectStationsReached(page);
});

test('Enter and Go search from the station the field names, and Go from none without a match', async ({ page }) => {
    await openPage(page);
    const field = page.locator('#searchInput');

    await field.fill('alpha w');
    await field.press('Enter');
    await expect(field).toHaveValue(OTHER_START_NAME);

    await field.fill('no such station');
    await page.locator('#calculateBtn').click();
    await expect(page.locator('#stationResults .no-results')).toBeVisible();
    await expect(page.locator('#reachableCount')).toHaveText('—');

    await field.fill(START_NAME);
    await page.locator('#calculateBtn').click();
    await expect(page).toHaveURL(new RegExp(`from=${START_ID}`));
    await expectStationsReached(page);
});

test('Go with a name stations of several towns share opens the list and searches nothing', async ({ page }) => {
    await openPage(page);
    const seen = watchSearches(page);

    await page.locator('#searchInput').fill(SHARED_NAME);
    await page.locator('#calculateBtn').click();

    await expect(page.locator('#stationResults [role="status"]')).toHaveText('Pick a station first');
    await expect(page.locator('#stationResults .station-item')).not.toHaveCount(0);
    await expect(page.locator('#searchInput')).toHaveValue(SHARED_NAME);
    await expect(page.locator('#reachableCount')).toHaveText('—');
    expect(seen).toEqual({ stream: 0, browser: 0 });
});

test('the arrow keys mark a result and Enter picks it', async ({ page }) => {
    await openPage(page);
    const field = page.locator('#searchInput');

    await field.fill('alpha');
    const second = page.locator('#stationResults .station-item').nth(1);
    const name = await second.getAttribute('data-name');
    await field.press('ArrowDown');
    await field.press('ArrowDown');
    await expect(second).toHaveAttribute('aria-selected', 'true');
    await field.press('Enter');

    await expect(field).toHaveValue(name);
    await expect(page.locator('#stationResults .station-item')).toHaveCount(0);
});

test('a single station reached is counted in the singular', async ({ page }) => {
    await openPage(page, '/?from=iota:I1&transfers=0');

    await expect(page.locator('#reachableCount')).toHaveText('1');
    await expect(page.locator('#reachableUnit')).toHaveText('station');
});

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

test('a repeated search is answered from the page\'s memory only on the same day', async ({ page }) => {
    const seen = watchSearches(page);
    const searches = () => seen.stream + seen.browser;
    // Half an hour before and after midnight on the timetables' clock
    await page.clock.setFixedTime('2026-01-31T22:30:00Z');
    await openPage(page);
    await searchFromStart(page);
    await expect(page.locator('#resultsSection')).toBeEnabled();
    await expect.poll(searches).toBe(1);

    await page.locator('#calculateBtn').click();
    await expect(page.locator('#resultsSection')).toBeEnabled();
    expect(searches()).toBe(1);

    await page.clock.setFixedTime('2026-01-31T23:30:00Z');
    await page.locator('#calculateBtn').click();
    await expect.poll(searches).toBe(2);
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

test('the browser engine searches on several threads, on a page isolated from others', async ({ page }) => {
    const engineLoaded = page.waitForEvent('console', message => message.text().startsWith('Searches now run'));
    await openPage(page);

    expect((await engineLoaded).text()).toMatch(/threads [2-4]$/);
    expect(await page.evaluate(() => crossOriginIsolated)).toBe(true);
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

test.describe('in German', () => {
    test.use({ locale: 'de-DE' });

    test('the sources are listed by their German country names', async ({ page }) => {
        await openPage(page);

        const countries = await page.locator('.about-sources b:is([data-region], [data-i18n])').allTextContents();

        expect(countries).toContain('Österreich');
        expect(countries).toEqual([...countries].sort((a, b) => a.localeCompare(b, 'de')));
    });

    test('the search bar with its longer words fits a narrow phone', async ({ page }) => {
        await page.setViewportSize(NARROW_PHONE);
        await openPage(page);

        await expectNoWiderThanTheScreen(page);
    });
});

test('the changes go up to 10, which a phone shows whole', async ({ page }) => {
    await page.setViewportSize(NARROW_PHONE);
    await openPage(page);
    const count = page.locator('#transferInput');
    for (let changes = 2; changes <= 10; changes++) await page.locator('#transferPlus').click();

    await expect(count).toHaveValue('10');
    await expect(page.locator('#transferPlus')).toBeDisabled();
    expect(await count.evaluate(input => input.scrollWidth <= input.clientWidth)).toBe(true);
    await expectNoWiderThanTheScreen(page);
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
    let isOutdated = false;
    // Set up before the page opens: later it would wait for the engine's helpers, which sleep between searches
    await page.route('**/api/browser-data', async route => {
        const response = await route.fetch();
        const server = await response.json();
        await route.fulfill({ response, json: isOutdated ? { ...server, today: '2000-01-01' } : server });
    });
    await openPage(page);
    await engineLoaded;
    // The engine is ready, but the server has loaded new data since: its search fails
    isOutdated = true;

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

/** Holds back the next journey answer until release() is called. */
async function holdNextJourney(page) {
    let release;
    const released = new Promise(resolve => { release = resolve; });
    await page.route(JOURNEY_URL, async route => {
        const response = await route.fetch();
        await released;
        await route.fulfill({ response });
    }, { times: 1 });
    return release;
}

test('a journey that loads late does not replace the one picked after it', async ({ page }) => {
    await searchOnServer(page);
    await openPage(page);
    await searchFromStart(page);
    await expectStationsReached(page);
    await page.locator('#resultsSection').click();
    const release = await holdNextJourney(page);
    const lateRequest = page.waitForRequest(JOURNEY_URL);
    await page.locator('#resultListRows .result-row').filter({ hasNotText: DESTINATION }).first().click();
    await lateRequest;
    await page.locator('#resultListRows .result-row', { hasText: DESTINATION }).click();
    const destination = page.locator('#stationDetailsBody .journey-dest');
    await expect(destination).toContainText(DESTINATION);

    const lateAnswer = page.waitForResponse(JOURNEY_URL);
    release();
    await (await lateAnswer).finished();

    await expect(destination).toContainText(DESTINATION);
});

test('a new search closes the open journey and drops one still loading', async ({ page }) => {
    await searchOnServer(page);
    await openPage(page, `/?from=${START_ID}&transfers=2`);
    await expectStationsReached(page);
    await openJourneyToDestination(page);
    const column = page.locator('#stationDetails');

    await page.locator('#transferInput').fill('1');
    await page.locator('#calculateBtn').click();
    await expect(column).toBeHidden();
    await expectStationsReached(page);

    await page.locator('#resultsSection').click();
    const release = await holdNextJourney(page);
    const lateRequest = page.waitForRequest(JOURNEY_URL);
    await page.locator('#resultListRows .result-row').first().click();
    await lateRequest;
    await page.locator('#transferInput').fill('0');
    await page.locator('#calculateBtn').click();
    const lateAnswer = page.waitForResponse(JOURNEY_URL);
    release();
    await (await lateAnswer).finished();

    await expect(page.locator('#resultList')).toBeVisible();
    await expect(page.locator('#stationDetailsBody')).toBeHidden();
});

test('the server streams stations whole until the page has their names, then by ID', async ({ page }) => {
    // An engine the page doesn't have, so it searches on the server but still knows the regions
    await page.route('**/api/browser-data', async route => {
        const response = await route.fetch();
        await route.fulfill({ response, json: { ...await response.json(), engineVersion: 'newer' } });
    });
    const sendLabels = await holdBack(page, LABELS_URL);
    await openPage(page);
    await searchFromStart(page);
    await expectStationsReached(page);
    await sendLabels();

    await page.locator('#transferInput').fill('3');
    const secondStream = page.waitForRequest(request => request.url().includes(`${STREAM_PATH}?`));
    await page.locator('#calculateBtn').click();
    // Asked for again, as WebKit keeps no body of a stream the page has closed
    const events = await (await page.request.get((await secondStream).url())).text();

    expect(events).toContain('"ids":[');
    expect(events).not.toContain(DESTINATION);
    await expectStationsReached(page);
    await openJourneyToDestination(page);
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
