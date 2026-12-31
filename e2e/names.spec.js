// Stations by number (#481) on the path a phone takes, the server's stream: their names come from the files of names by
// area once the list or a journey shows them, and whatever fails there, the page has the stations sent whole.
import { devices, expect, test } from '@playwright/test';
import {
    DESTINATION, expectStationsReached, holdBack, JOURNEY_URL, BASE_MAP_URL, openForm, openJourneyToDestination, openPage,
    searchFromStart, START_ID, START_NAME, STREAM_PATH
} from './helpers.js';

const HUBS_URL = '**/tiles/names/*/*/hubs-*.json';
const FILES_URL = '**/tiles/names/**';

// A phone does not run the browser engine, so it searches on the server
// Without the device's browser, which the project chooses
const { defaultBrowserType: phoneBrowser, ...PHONE } = devices['Pixel 7'];
const { defaultBrowserType: desktopBrowser, ...DESKTOP } = devices['Desktop Chrome'];
test.use(PHONE);

/** The address of each request the page sends to the path, as it sends them. */
function watch(page, path) {
    const seen = [];
    page.on('request', request => {
        const url = new URL(request.url());
        if (url.pathname.startsWith(path)) seen.push(url);
    });
    return seen;
}

/** The names of the list's rows, once it has them. */
async function listedNames(page) {
    await page.locator('#resultsSection').click();
    const names = page.locator('#resultListRows .result-name');
    await expect(names.first()).toHaveText(/\S/);
    return (await names.allTextContents()).sort();
}

/** The names the server gives the stations of a search sent whole. */
async function wholeNames(page) {
    const url = `${STREAM_PATH}?stationId=${START_ID}&maxTransfers=2`;
    const events = await (await page.request.get(url)).text();
    return [...events.matchAll(/^data:(.*"others".*)$/gm)].flatMap(([, data]) => JSON.parse(data).others)
        .map(station => station.stopName).sort();
}

test('a search answered by number lists the stations by name and opens a journey', async ({ page }) => {
    const streams = watch(page, STREAM_PATH);
    const journeys = watch(page, '/api/reachability/journey');
    await openPage(page);

    await searchFromStart(page);
    await expectStationsReached(page);

    expect(await listedNames(page)).toEqual(await wholeNames(page));
    await page.locator('#resultListRows .result-row', { hasText: DESTINATION }).click();
    await expect(page.locator('#stationDetailsBody .journey-dest')).toContainText(DESTINATION);
    await expect(page.locator('#stationDetailsBody .journey-note', { hasText: 'Trips like this' })).toBeVisible();
    expect(streams[0].searchParams.has('numbers')).toBe(true);
    expect(streams).toHaveLength(1);
    expect(journeys[0].searchParams.has('targetNumber')).toBe(true);
});

// The page sets its language after its modules have run
test.describe('in German', () => {
    test.use({ locale: 'de-DE' });

    test('the names files are those of the page\'s language', async ({ page }) => {
        const files = watch(page, '/tiles/names/');
        await openForm(page);
        await searchFromStart(page);
        await expectStationsReached(page);

        await listedNames(page);

        expect(files.some(url => url.pathname.endsWith('/hubs-de.json'))).toBe(true);
        expect(files.filter(url => url.pathname.endsWith('-en.json'))).toHaveLength(0);
    });
});

test('names that are late show once they come', async ({ page }) => {
    const sendHubs = await holdBack(page, HUBS_URL);
    // Without a map, so that only the list asks for names
    await page.route(BASE_MAP_URL, route => route.abort());
    await openForm(page);
    await searchFromStart(page);
    await expectStationsReached(page);

    await page.locator('#resultsSection').click();
    await expect(page.locator('#resultListCount')).toHaveText('Loading station names…');
    await expect(page.locator('#resultListRows .result-row')).toHaveCount(0);
    await sendHubs();

    await expect(page.locator('#resultListRows .result-name', { hasText: DESTINATION })).toBeVisible();
});

test('a names file that does not come has the stations asked for whole', async ({ page }) => {
    await page.route(FILES_URL, route => route.abort());
    const streams = watch(page, STREAM_PATH);
    await openPage(page);
    await searchFromStart(page);
    await expectStationsReached(page);

    await openJourneyToDestination(page);

    expect(streams.at(-1).searchParams.has('numbers')).toBe(false);
});

test('an answer that cannot be read is asked for again whole', async ({ page }) => {
    await page.route(`**${STREAM_PATH}?*numbers=*`, async route => {
        const response = await route.fetch();
        const body = (await response.text()).replace(/"packed":"..../g, '"packed":"AAAA');
        await route.fulfill({ response, body });
    });
    const streams = watch(page, STREAM_PATH);
    await openPage(page);
    await searchFromStart(page);
    await expectStationsReached(page);

    await openJourneyToDestination(page);

    expect(streams).toHaveLength(2);
    expect(streams[1].searchParams.has('numbers')).toBe(false);
});

test('a journey whose names files are gone is found again by ID', async ({ page }) => {
    await page.route(`${JOURNEY_URL.slice(0, -2)}?*targetNumber=*`, route => route.fulfill({ status: 410 }));
    const journeys = watch(page, '/api/reachability/journey');
    await openPage(page);
    await searchFromStart(page);
    await expectStationsReached(page);

    await openJourneyToDestination(page);

    expect(journeys.map(url => url.searchParams.has('targetId'))).toEqual([false, true]);
});

// The mini profile lists no city, so the search field is given one that the server knows as its main station
test('a search from a city is answered by number and opens a journey', async ({ page }) => {
    const city = { id: 'city:alpha', name: 'Alphaville', country: 'AT', latitude: 48.2, longitude: 16.2,
        connections: 3, cityStations: [
            { id: START_ID, name: START_NAME, country: 'AT', latitude: 48.2, longitude: 16.2 },
            { id: 'alpha:A4', name: 'Alpha West', country: 'AT', latitude: 48.1, longitude: 15.9 }] };
    await page.route('**/api/stations/search?*', route => route.fulfill({ json: [city] }));
    await page.route('**/api/reachability/**', route => route.continue({
        url: route.request().url().replace(encodeURIComponent(city.id), encodeURIComponent(START_ID)) }));
    const streams = watch(page, STREAM_PATH);
    await openPage(page);
    await page.locator('#searchInput').fill('Alphaville');
    await page.locator(`#stationResults .station-item[data-id="${city.id}"]`).click();
    await page.locator('#transferInput').fill('2');

    await page.locator('#calculateBtn').click();
    await expectStationsReached(page);
    await openJourneyToDestination(page);

    expect(streams[0].searchParams.get('stationId')).toBe(city.id);
    expect(streams[0].searchParams.has('numbers')).toBe(true);
    expect(streams).toHaveLength(1);
});

test.describe('on a computer', () => {
    test.use(DESKTOP);

    test('the map loads the names of the view by area, not of whole regions', async ({ page }) => {
        const files = watch(page, '/tiles/names/');
        const labels = watch(page, '/api/station-labels');
        // A search's start marks the place in the view to zoom in on, one with stations around it
        await openPage(page, `/?from=${START_ID}&transfers=0`);
        await expectStationsReached(page);

        await expect.poll(() => files.some(url => url.pathname.endsWith('/hubs-en.json'))).toBe(true);
        const cells = () => files.filter(url => /\/\d+-(8|10)\.bin$/.test(url.pathname)).length;
        // Closer in, the cells the view shows are loaded too
        await expect.poll(async () => {
            await page.locator('.start-marker').hover();
            await page.mouse.wheel(0, -600);
            return cells();
        }).toBeGreaterThan(0);
        expect(labels).toHaveLength(0);
    });
});
