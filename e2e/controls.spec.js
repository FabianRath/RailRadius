// The controls around a search: the form's options, the map, the list and the journey column, and what the page does
// when the server or the engine fails.
import { expect, test } from '@playwright/test';
import {
    DESTINATION, expectStationsReached, holdBack, openJourneyToDestination, openPage, pickStart, searchFromStart,
    searchOnServer, START_ID, START_NAME, STREAM_PATH, watchSearches
} from './helpers.js';

const DEEP_LINK = `/?from=${START_ID}&transfers=2`;
const NETWORK_NOTE = 'Network reach: shows where the tracks connect';
// Reached directly, on a journey that does not pass the destination
const OTHER_DESTINATION = 'Alpha North';

/**
 * Keeps the page's map in window.testMap, taken at its next fit (a journey picked from the list), so a test can find
 * stations on it without the app exposing anything.
 */
async function watchMap(page) {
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
async function placeOf(page, name) {
    return (await (await page.request.get('/api/station-labels')).json()).find(station => station.name === name);
}

/** Where the station's drawn dot lies on the screen, once the map has come to rest with it; key: its dot's. */
async function dotPosition(page, name, key) {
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

/** The stations with a visible dot in view. */
function drawnStations(page) {
    return page.evaluate(() => [...new Set(window.testMap.queryRenderedFeatures()
        .filter(feature => feature.layer.type === 'circle' && feature.layer.paint['circle-opacity'] !== 0)
        .map(feature => feature.properties.stopId))]);
}

/** Lines drawn from data the page gave the map, not from its tiles: the journey's. */
function drawnDataLines(page) {
    return page.evaluate(() => window.testMap.queryRenderedFeatures().filter(feature =>
        feature.layer.type === 'line' && window.testMap.getSource(feature.source).type === 'geojson').length);
}

test('the map draws the results and the journey, names a hovered dot and opens a clicked one', async ({ page }) => {
    await openPage(page, DEEP_LINK);
    await expect(page.locator('#searchInput')).toHaveValue(new RegExp(START_NAME));
    await expect(page.locator('#transferInput')).toHaveValue('2');
    await expectStationsReached(page);
    await expect(page.locator('.start-marker')).toBeVisible();
    await watchMap(page);
    await openJourneyToDestination(page);
    const stationId = await page.locator('#resultListRows .result-row', { hasText: DESTINATION })
        .getAttribute('data-id');
    await expect.poll(() => drawnDataLines(page)).toBeGreaterThan(0);
    const column = page.locator('#stationDetails');
    await page.locator('#stationDetailsClose').click();
    await expect(column).toBeHidden();
    await expect.poll(() => drawnDataLines(page)).toBe(0);

    const dot = await dotPosition(page, DESTINATION, stationId);
    await page.mouse.move(dot.x, dot.y);
    await expect(page.locator('.station-hover')).toHaveText(DESTINATION);
    await page.mouse.click(dot.x, dot.y);
    await expect(page.locator('#stationDetailsBody .journey-dest')).toContainText(DESTINATION);

    // The map's left edge, away from every station
    const map = await page.locator('#map').boundingBox();
    await page.mouse.click(map.x + 5, map.y + map.height / 2);
    await expect(column).toBeHidden();
});

test('an open journey draws only its own stops, and closing it brings the others back', async ({ page }) => {
    await openPage(page, DEEP_LINK);
    await expectStationsReached(page);
    await watchMap(page);
    await page.locator('#resultsSection').click();
    const rows = page.locator('#resultListRows .result-row');
    const otherId = await rows.filter({ hasText: DESTINATION }).getAttribute('data-id');
    const shownId = await rows.filter({ hasText: OTHER_DESTINATION }).getAttribute('data-id');
    await rows.filter({ hasText: OTHER_DESTINATION }).click();
    const column = page.locator('#stationDetails');
    await expect(page.locator('#stationDetailsBody .journey-dest')).toContainText(OTHER_DESTINATION);
    // Far enough out that the hidden destination is in view too
    await page.evaluate(() => window.testMap.jumpTo({ zoom: window.testMap.getZoom() - 3 }));
    await expect.poll(async () => {
        const drawn = await drawnStations(page);
        return drawn.includes(shownId) && !drawn.includes(otherId);
    }).toBe(true);

    const hidden = await placeOf(page, DESTINATION);
    const at = await page.evaluate(({ longitude, latitude }) => {
        const point = window.testMap.project([longitude, latitude]);
        const box = window.testMap.getCanvas().getBoundingClientRect();
        return { x: box.left + point.x, y: box.top + point.y };
    }, hidden);
    await page.mouse.move(at.x, at.y);
    await expect(page.locator('.station-hover')).toHaveCount(0);
    // A hidden dot is empty map to a click, which closes the column
    await page.mouse.click(at.x, at.y);
    await expect(column).toBeHidden();

    await expect.poll(() => drawnStations(page)).toContain(otherId);
});

test('the form\'s options reach the search, and an impossible wait range sends none', async ({ page }) => {
    await searchOnServer(page);
    const seen = watchSearches(page);
    await openPage(page);
    await pickStart(page);
    await page.locator('#optionsToggle').click();
    await page.locator('#minTransferTime').fill('200');
    await page.locator('#maxTransferTime').fill('100');
    await page.keyboard.press('Escape');
    await expect(page.locator('#minTransferTime')).toBeHidden();
    await expect(page.locator('#optionsToggle')).toBeFocused();

    await page.locator('#calculateBtn').click();

    await expect(page.locator('#transferTimeError')).toBeVisible();
    expect(seen.stream).toBe(0);

    await page.locator('#maxTransferTime').fill('300');
    await expect(page.locator('#transferTimeError')).toBeHidden();
    await page.locator('#maxJourneyTime').fill('5');
    await page.locator('#networkToggle').click();
    await page.locator('input[name="networkMode"][value="theoretical"]').check();
    await page.locator('#wholeTimetable').check();
    const stream = page.waitForRequest(request => new URL(request.url()).pathname === STREAM_PATH);
    await page.locator('#calculateBtn').click();

    const params = new URL((await stream).url()).searchParams;
    expect(Object.fromEntries(['maxJourneyHours', 'minTransferMinutes', 'maxTransferMinutes', 'mode', 'horizon']
        .map(name => [name, params.get(name)]))).toEqual({ maxJourneyHours: '5', minTransferMinutes: '200',
        maxTransferMinutes: '300', mode: 'theoretical', horizon: 'all' });
    // While a search runs, Go would only stop it
    await expect(page.locator('#calculateBtn')).not.toHaveClass(/btn-loading/);

    await page.locator('#networkToggle').click();
    await page.locator('input[name="networkMode"][value="network"]').check();
    await expect(page.locator('#wholeTimetable')).toBeDisabled();
    await page.locator('#calculateBtn').click();
    await expectStationsReached(page);
    await page.locator('#resultsSection').click();
    await expect(page.locator('.result-sort')).toBeHidden();
    await page.locator('#resultListRows .result-row').first().click();
    await expect(page.locator('#stationDetailsBody .journey-note', { hasText: NETWORK_NOTE })).toBeVisible();
});

test('the list filters and sorts, and Back, Close and Escape leave the journey column', async ({ page }) => {
    await openPage(page, DEEP_LINK);
    await expectStationsReached(page);
    const column = page.locator('#stationDetails');
    const rows = page.locator('#resultListRows .result-row');
    const filter = page.locator('#resultFilter');
    await page.locator('#resultsSection').click();
    // The rows come once their names are there
    await expect(rows.first()).toBeVisible();
    const all = await rows.count();

    await filter.fill(DESTINATION);
    await expect(rows).toHaveCount(1);
    await expect(page.locator('#resultListCount')).toHaveText(`1 of ${all} stations`);
    await filter.press('Escape');
    await expect(filter).toHaveValue('');
    await expect(rows).toHaveCount(all);
    await expect(column).toBeVisible();

    // Escape and a press outside close an option's panel, not the column
    const panel = page.locator('#networkPanel');
    await page.locator('#networkToggle').click();
    await page.keyboard.press('Escape');
    await expect(panel).toBeHidden();
    await expect(column).toBeVisible();
    await page.locator('#networkToggle').click();
    await page.locator('#reachableUnit').click();
    await expect(panel).toBeHidden();

    const destination = rows.filter({ hasText: DESTINATION });
    await destination.click();
    await page.locator('#stationDetailsBack').click();
    await expect(destination).toBeFocused();
    await page.locator('#stationDetailsClose').click();
    await expect(column).toBeHidden();
    await page.locator('#resultsSection').click();
    await page.keyboard.press('Escape');
    await expect(column).toBeHidden();
});

/** Has the server's stream answer a search with these made up stations. */
async function streamStations(page, stations) {
    await searchOnServer(page);
    const rounds = [...new Set(stations.map(station => station.transfers))].sort();
    await page.route(`**${STREAM_PATH}**`, route => route.fulfill({
        contentType: 'text/event-stream',
        body: rounds.map(transfers => `event:stations\ndata:${JSON.stringify(
            { transfers, others: stations.filter(station => station.transfers === transfers) })}\n\n`).join('')
            + `event:done\ndata:${JSON.stringify({ total: stations.length, calculationTimeMs: 1 })}\n\n`
    }));
}

test('"show more" adds the next rows under those shown, and a new order starts over', async ({ page }) => {
    // Two pages and a half; by changes the order is the reverse of the order by time
    const stations = Array.from({ length: 450 }, (_, i) => ({ stopId: `x:${i}`,
        stopName: `Stop ${String(i).padStart(3, '0')}`, transfers: i < 225 ? 1 : 0, totalDurationMinutes: i + 1 }));
    const byTime = stations.map(station => station.stopName);
    const byChanges = [...byTime.slice(225), ...byTime.slice(0, 225)];
    await streamStations(page, stations);
    await openPage(page);
    await searchFromStart(page);
    await expect(page.locator('#reachableCount')).toHaveText('450');
    await page.locator('#resultsSection').click();
    const names = page.locator('#resultListRows .result-name');
    const more = page.locator('#resultListMore');
    const scrolled = () => page.locator('#resultList').evaluate(list => list.scrollTop);
    await expect(names).toHaveText(byTime.slice(0, 200));
    await more.scrollIntoViewIfNeeded();
    const before = await scrolled();

    await more.click();

    await expect(names).toHaveText(byTime.slice(0, 400));
    expect(await scrolled()).toBe(before);
    await expect(more).toBeFocused();
    await expect(more).toHaveText('Show 50 more');
    await more.click();
    await expect(names).toHaveText(byTime);
    await expect(more).toBeHidden();

    await page.locator('.result-sort-btn[data-sort="changes"]').click();
    await expect(names).toHaveText(byChanges.slice(0, 200));
    await more.click();
    await expect(names).toHaveText(byChanges.slice(0, 400));
});

test('"show more" gives the rows shown the names that have loaded since', async ({ page }) => {
    const stations = Array.from({ length: 250 }, (_, i) => ({ stopId: `x:${i}`, stopName: `Stop ${i}`, transfers: 0,
        totalDurationMinutes: i + 1 }));
    await streamStations(page, stations);
    let answerNames;
    const namesAsked = new Promise(resolve => { answerNames = resolve; });
    await page.route('**/api/station-names**', async route => {
        await namesAsked;
        await route.fulfill({ json: { 'x:0': 'First', 'x:249': 'Last' } });
    });
    await openPage(page);
    await searchFromStart(page);
    await page.locator('#resultsSection').click();
    const names = page.locator('#resultListRows .result-name');
    await expect(names.first()).toHaveText('Stop 0');

    answerNames();
    await expect.poll(() => page.evaluate(async () =>
        (await import('/js/station-names.js')).stationName('x:0', 'not loaded'))).toBe('First');
    await page.locator('#resultListMore').click();

    await expect(names).toHaveCount(250);
    await expect(names.first()).toHaveText('First');
    await expect(names.last()).toHaveText('Last');
});

// A station only a line without timetable serves (#297): the mini data has none, so the server's answers are made up
const UNTIMED = { id: 'osm:1', name: 'Мост', country: 'RS', latitude: 48.21, longitude: 16.1, connections: 1 };
const UNTIMED_REACHED = { stopId: UNTIMED.id, stopName: UNTIMED.name, transfers: 0, untimed: true };
const UNTIMED_NAMES = '**/api/station-names?*untimed=true';

/** Chooses the network in its dropdown. */
async function chooseMode(page, mode) {
    await page.locator('#networkToggle').click();
    await page.locator(`input[name="networkMode"][value="${mode}"]`).check();
    await page.keyboard.press('Escape');
}

test('the names of stations without timetable are asked for when the network reach is chosen', async ({ page }) => {
    await streamStations(page, [UNTIMED_REACHED]);
    let asked = 0;
    let answerNames;
    const namesAnswered = new Promise(resolve => { answerNames = resolve; });
    await page.route(UNTIMED_NAMES, async route => {
        asked++;
        // The first request fails
        if (asked === 1) return route.abort();
        await namesAnswered;
        return route.fulfill({ json: { [UNTIMED.id]: 'Most' } });
    });
    await openPage(page);
    await searchFromStart(page);
    await expectStationsReached(page);
    expect(asked).toBe(0);

    const failed = page.waitForEvent('requestfailed', request => request.url().includes('untimed=true'));
    await chooseMode(page, 'network');
    await failed;
    await chooseMode(page, 'live');
    await chooseMode(page, 'network');
    // A search before the names are there: its list is written again when they come
    await page.locator('#calculateBtn').click();
    await page.locator('#resultsSection').click();
    const names = page.locator('#resultListRows .result-name');
    await expect(names).toHaveText([UNTIMED.name]);
    answerNames();
    await expect(names).toHaveText(['Most']);

    await chooseMode(page, 'theoretical');
    await chooseMode(page, 'network');
    expect(asked).toBe(2);
});

test('a link to the network reach names its station without timetable and the search matches', async ({ page }) => {
    await streamStations(page, [{ ...UNTIMED_REACHED, stopId: 'osm:2', stopName: 'Нови Сад' }]);
    await page.route('**/api/stations/osm%3A1', route => route.fulfill({ json: UNTIMED }));
    await page.route('**/api/stations/search?*', route => route.fulfill({ json: [UNTIMED] }));
    let answerNames;
    const namesAnswered = new Promise(resolve => { answerNames = resolve; });
    let asked = 0;
    await page.route(UNTIMED_NAMES, async route => {
        asked++;
        await namesAnswered;
        await route.fulfill({ json: { 'osm:1': 'Most', 'osm:2': 'Novi Sad' } });
    });
    const stationAnswered = page.waitForResponse('**/api/stations/osm%3A1');
    await openPage(page, `/?from=${UNTIMED.id}&transfers=2&mode=network`);
    await stationAnswered;
    const field = page.locator('#searchInput');
    await expect(field).toHaveValue('');

    answerNames();

    await expect(field).toHaveValue('Most');
    await expectStationsReached(page);
    await page.locator('#resultsSection').click();
    await expect(page.locator('#resultListRows .result-name')).toHaveText(['Novi Sad']);
    await field.fill('Mos');
    await expect(page.locator('#stationResults .station-item')).toContainText('Most');
    expect(asked).toBe(1);
});

test('the list is sorted by journey time, or by changes', async ({ page }) => {
    // The mini trains' fastest stations are also those with the fewest changes, so two made up ones
    const stations = [
        { stopId: 'x:fast', stopName: 'Fast With Changes', transfers: 2, totalDurationMinutes: 10 },
        { stopId: 'x:slow', stopName: 'Slow Direct', transfers: 0, totalDurationMinutes: 90 }
    ];
    await streamStations(page, stations);
    await openPage(page);
    await searchFromStart(page);
    await expectStationsReached(page);
    await page.locator('#resultsSection').click();
    const names = page.locator('#resultListRows .result-name');
    await expect(names).toHaveText(['Fast With Changes', 'Slow Direct']);

    await page.locator('.result-sort-btn[data-sort="changes"]').click();

    await expect(names).toHaveText(['Slow Direct', 'Fast With Changes']);
    await expect(page.locator('.result-sort-btn[data-sort="changes"]')).toHaveAttribute('aria-pressed', 'true');
});

test('the round-trip note names the station as the rest of the journey does', async ({ page }) => {
    await searchOnServer(page);
    await page.route('**/api/station-names?*', route => route.fulfill({ json: { 'alpha:A1': 'Alpha Translated' } }));
    await page.route('**/api/reachability/journey**', async route => {
        const response = await route.fetch();
        await route.fulfill({ response, json: { ...await response.json(), roundTripStation: START_NAME } });
    });
    await openPage(page, DEEP_LINK);
    await expectStationsReached(page);
    await openJourneyToDestination(page);

    const note = page.locator('#stationDetailsBody .journey-note', { hasText: 'Alpha' });
    await expect(note).toContainText('Alpha Translated');
});

test('Go stops a running search', async ({ page }) => {
    await searchOnServer(page);
    // Never answered
    await page.route(`**${STREAM_PATH}**`, () => {});
    await openPage(page);
    const go = page.locator('#calculateBtn');
    const stream = page.waitForRequest(`**${STREAM_PATH}**`);
    await searchFromStart(page);
    await stream;
    await expect(go).toHaveClass(/btn-loading/);

    await go.click();

    await expect(page.locator('#statusMessage')).toHaveText('Cancelled');
    await expect(go).not.toHaveClass(/btn-loading/);
    await expect(page.locator('#reachableCount')).toHaveText('—');
});

test('a refused search\'s message does not appear over the search started after it', async ({ page }) => {
    await searchOnServer(page);
    let streams = 0;
    const refusal = { reason: 'BUSY', message: 'Busy' };
    await page.route(`**${STREAM_PATH}**`, route => ++streams > 1 ? undefined : route.fulfill({
        contentType: 'text/event-stream', body: `event:error\ndata:${JSON.stringify(refusal)}\n\n`
    }));
    await openPage(page);
    // The page asks for the server's health before it says why a search failed
    const answerHealth = await holdBack(page, '**/api/health');
    const asked = page.waitForRequest('**/api/health');
    await searchFromStart(page);
    await asked;
    await page.locator('#calculateBtn').click();
    await expect.poll(() => streams).toBe(2);

    await answerHealth();

    await expect(page.locator('#calculateBtn')).toHaveClass(/btn-loading/);
    await expect(page.locator('#statusMessage')).toBeHidden();
});

test('a lost server shows the updating notice until it is back', async ({ page }) => {
    await searchOnServer(page);
    await openPage(page);
    await page.route(`**${STREAM_PATH}**`, route => route.abort());
    await page.route('**/api/health', route => route.abort());

    await searchFromStart(page);

    const notice = page.locator('#updatingNotice');
    await expect(notice).toBeVisible();
    await expect(page.locator('#statusMessage')).toBeHidden();
    await page.unroute('**/api/health');
    // The page asks again every 5 s
    await expect(notice).toBeHidden({ timeout: 10_000 });
});

test('a search goes to the server when the browser engine fails to load', async ({ page }) => {
    await page.route('**/engine/search.wasm', route => route.abort());
    const seen = watchSearches(page);
    await openPage(page);

    await searchFromStart(page);
    await expectStationsReached(page);
    await openJourneyToDestination(page);

    expect(seen.stream).toBeGreaterThan(0);
    expect(seen.browser).toBe(0);
});

test('Escape closes a dialog and leaves the journey behind it', async ({ page }) => {
    await openPage(page, DEEP_LINK);
    await expectStationsReached(page);
    await openJourneyToDestination(page);
    await page.locator('#aboutOpen').click();
    await expect(page.locator('#aboutPanel')).toBeVisible();

    await page.keyboard.press('Escape');

    await expect(page.locator('#aboutPanel')).toBeHidden();
    await expect(page.locator('#stationDetails')).toBeVisible();
});

test('the list of a new search opens at its top', async ({ page }) => {
    const stations = Array.from({ length: 100 }, (_, i) =>
        ({ stopId: `x:${i}`, stopName: `Stop ${i}`, transfers: 0, totalDurationMinutes: i + 1 }));
    await streamStations(page, stations);
    await page.route('**/api/reachability/journey**', route => route.fulfill({ json: { ...stations[60], legs: [] } }));
    await openPage(page);
    await searchFromStart(page);
    await expect(page.locator('#reachableCount')).toHaveText('100');
    await page.locator('#resultsSection').click();
    await page.locator('#resultListRows .result-row').nth(60).click();
    await expect(page.locator('#stationDetailsBody')).toBeVisible();

    await page.locator('#transferInput').fill('3');
    await page.locator('#calculateBtn').click();
    await expect(page.locator('#stationDetails')).toBeHidden();
    await page.locator('#resultsSection').click();

    await expect(page.locator('#resultListRows .result-row').first()).toBeInViewport();
});
