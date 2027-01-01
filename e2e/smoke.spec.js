// Smoke test of the page on the mini profile's made-up stations (#308): what the DOM-free unit tests in
// frontend/test/ can't reach, i.e. the modules that touch the page, the stream over HTTP, the engine's worker and
// MapLibre. Alpha Central reaches Beta City with one change (backend/src/test/resources/gtfs-mini/README.md).
import { expect, test } from '@playwright/test';
import { createHash } from 'node:crypto';
import {
    DESTINATION, engineLoaded, expectMap, expectStationsReached, holdBack, JOURNEY_URL, BASE_MAP_URL, openForm,
    openJourneyToDestination, openPage, searchFromStart, searchOnServer, START_ID, START_NAME, STREAM_PATH,
    watchSearches
} from './helpers.js';

const OTHER_START_NAME = 'Alpha West';
const OTHER_START_ID = 'alpha:A4';
// Chain Junction Hbf and Epsilon Junction, 180 km apart and as well connected
const SHARED_NAME = 'Junction';
const LABELS_URL = '**/api/station-labels**';
const NARROW_PHONE = { width: 360, height: 800 };

/** The mini profile has no Krems Bahnhof, Austria's example, so its lookup gets Alpha Central. */
async function answerExampleLookup(page) {
    await page.route('**/api/stations/search?*', route => route.continue({
        url: route.request().url().replace('Krems%20Bahnhof', encodeURIComponent(START_NAME))
    }));
}

async function expectNoWiderThanTheScreen(page) {
    expect(await page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(0);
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

    test('station names that failed to load at the start are asked for again once the map moves', async ({ page }) => {
        // At a known country the map starts near enough to name stations.
        // No region list, so one request for the names of every region
        await page.route('**/api/browser-data**', route => route.abort());
        let asked = 0;
        await page.route(LABELS_URL, route => ++asked === 1 ? route.abort() : route.continue());
        await openPage(page);
        await expect.poll(() => asked).toBe(1);

        await expect.poll(async () => {
            await page.locator('.maplibregl-ctrl-zoom-in').click();
            return asked;
        }).toBeGreaterThan(1);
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

test('a link with a station\'s old ID searches from its present one, which the address then shows', async ({ page }) => {
    const oldId = 'alpha:OLD';
    await page.route(`**/api/stations/${encodeURIComponent(oldId)}`, route => route.continue({
        url: route.request().url().replace(encodeURIComponent(oldId), encodeURIComponent(START_ID))
    }));
    await openPage(page, `/?from=${oldId}&transfers=2`);

    await expect(page.locator('#searchInput')).toHaveValue(START_NAME);
    await expect(page).toHaveURL(new RegExp(`from=${START_ID}&`));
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

test('the first result is marked while the name is typed and Enter takes it, but Go does not', async ({ page }) => {
    await openPage(page);
    const field = page.locator('#searchInput');
    const first = page.locator('#stationResults .station-item').first();

    await field.fill('alph');
    await expect(first).toHaveAttribute('aria-selected', 'true');
    const name = await first.getAttribute('data-name');
    await page.locator('#calculateBtn').click();
    await expect(page.locator('#stationResults [role="status"]')).toHaveText('Pick a station first');
    await expect(field).toHaveValue('alph');

    await field.press('Enter');
    await expect(field).toHaveValue(name);

    // Faster than the list comes
    await field.fill('alph');
    await field.press('Enter');
    await expect(field).toHaveValue(name);
});

test('the arrow keys mark a result and Enter picks it', async ({ page }) => {
    await openPage(page);
    const field = page.locator('#searchInput');

    await field.fill('alpha');
    const second = page.locator('#stationResults .station-item').nth(1);
    const name = await second.getAttribute('data-name');
    await field.press('ArrowDown');
    await expect(second).toHaveAttribute('aria-selected', 'true');
    await field.press('Enter');

    await expect(field).toHaveValue(name);
    await expect(page.locator('#stationResults .station-item')).toHaveCount(0);
});

test('a search from a station whose timetable has run out says so, one the form limits does not', async ({ page }) => {
    // mu's trains ran until the end of 2025 (gtfs-mini/README.md)
    await openPage(page, '/?from=mu:M2&transfers=1');
    await expect(page.locator('#reachableCount')).toHaveText('0');
    await expect(page.locator('#statusMessage')).toContainText('December 31, 2025');

    const answered = page.waitForResponse('**/timetable-end*');
    // Its only train takes 40 minutes
    await openPage(page, `/?from=${OTHER_START_ID}&transfers=0&hours=0.5`);
    expect(await (await answered).json()).toMatchObject({ lastDay: null });
    await expect(page.locator('#reachableCount')).toHaveText('0');
    await expect(page.locator('#statusMessage')).toBeHidden();
});

test('a single station reached is counted in the singular', async ({ page }) => {
    await openPage(page, '/?from=iota:I1&transfers=0');

    await expect(page.locator('#reachableCount')).toHaveText('1');
    await expect(page.locator('#reachableUnit')).toHaveText('station');
});

test('a search streamed by the server lists its stations and opens a journey', async ({ page }) => {
    await searchOnServer(page);
    const seen = watchSearches(page);
    await openPage(page);

    await searchFromStart(page);
    await expectStationsReached(page);
    await openJourneyToDestination(page);
    await expect(page.locator('#stationDetailsBody')).toContainText('Trips like this: once a day');

    expect(seen.stream).toBeGreaterThan(0);
    expect(seen.browser).toBe(0);
});

test('a repeated search is answered from the page\'s memory only on the same day', async ({ page }) => {
    const seen = watchSearches(page);
    const searches = () => seen.stream + seen.browser;
    // Half an hour before and after midnight on the timetables' clock
    await page.clock.setFixedTime('2026-01-31T22:30:00Z');
    const loaded = engineLoaded(page);
    await openPage(page);
    await loaded;
    await searchFromStart(page);
    await expectStationsReached(page);
    await expect.poll(searches).toBe(1);
    const go = page.locator('#calculateBtn');
    const count = page.locator('#reachableCount');
    const found = await count.textContent();

    await go.click();
    // A search that ran again would mark Go at once and report itself before unmarking it
    await expect(go).not.toHaveClass(/btn-loading/);
    expect(searches()).toBe(1);
    await expect(count).toHaveText(found);
    await openJourneyToDestination(page);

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
    await expect(page.locator('#stationDetailsBody')).toContainText('Trips like this: once a day');

    expect(seen.browser).toBeGreaterThan(0);
    expect(seen.stream).toBe(0);
});

test('with data saving on, the timetable is not loaded and the server searches', async ({ page }) => {
    await page.addInitScript(() => Object.defineProperty(navigator, 'connection', { value: { saveData: true } }));
    const seen = watchSearches(page);
    const downloads = [];
    page.on('request', request => {
        const path = new URL(request.url()).pathname;
        if (/^\/(engine|api\/browser-data)\/./.test(path)) downloads.push(path);
    });
    await openPage(page);

    await searchFromStart(page);
    await expectStationsReached(page);
    await openJourneyToDestination(page);

    expect(seen).toEqual({ stream: 1, browser: 0 });
    expect(downloads).toEqual([]);
});

test('the browser engine searches on several threads, on a page isolated from others', async ({ page }) => {
    const loaded = engineLoaded(page);
    await openPage(page);

    expect((await loaded).text()).toMatch(/threads [2-4]$/);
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
    const toggled = await html.getAttribute('data-theme');

    await page.locator('#languageToggle').click();
    await page.locator('#languageOptions .language-option[lang="de"]').click();
    await expect(html).toHaveAttribute('lang', 'de');
    await expect(page.locator('#calculateBtn .btn-go')).toHaveText('Los');
    await expect(page).toHaveURL(new RegExp(`from=${START_ID}`));
    await expectStationsReached(page);
    // Both kept by the browser through the reload
    await expect(html).toHaveAttribute('data-theme', toggled);
    await expect(page.locator('#introHint')).toBeHidden();
});

test('the zoom buttons\' icons are inverted in the dark theme only', async ({ page }) => {
    await openPage(page);
    const icon = page.locator('.maplibregl-ctrl-zoom-in .maplibregl-ctrl-icon');
    await expect(icon).toHaveCSS('filter', 'none');

    await page.locator('#themeToggle').click();

    await expect(icon).toHaveCSS('filter', /invert/);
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

test('the About list of countries loads again after a failed request, also back in its first mode', async ({ page }) => {
    await page.route('**/api/coverage?mode=network', route => route.abort());
    await openPage(page);
    const countries = page.locator('#aboutCountries li');
    const openAbout = async mode => {
        await page.locator('#networkToggle').click();
        await page.locator(`input[name="networkMode"][value="${mode}"]`).check();
        await page.locator('#networkToggle').click();
        await page.locator('#aboutOpen').click();
    };
    await openAbout('live');
    await expect(countries).toContainText(['Austria']);
    await page.locator('#aboutClose').click();
    await openAbout('network');
    await expect(countries).toHaveText(['Country list unavailable']);
    await page.locator('#aboutClose').click();

    await openAbout('live');

    await expect(countries).toContainText(['Austria']);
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

test('a search whose helper thread stops goes to the server at once', async ({ page }) => {
    const seen = watchSearches(page);
    const warnings = [];
    page.on('console', message => { if (message.type() === 'warning') warnings.push(message.text()); });
    // The mini data is too small for the helpers to get work, so this engine hands one a thread that isn't there, which
    // stops it as an error in a search would, and waits for it forever
    await page.route('**/engine/engine.js', async route => {
        const response = await route.fetch();
        const loader = await response.text();
        const ready = 'wasm.use_threads(threads);';
        expect(loader).toContain(ready);
        await route.fulfill({ response, body: loader.replace(ready, `${ready}
            wasm = { ...wasm, search() {
                helpers.spawn(0);
                Atomics.wait(new Int32Array(memory.buffer), 0, 0);
            } };`).replace('const { module, wasm,', 'let { module, wasm,') });
    });
    const loaded = engineLoaded(page);
    await openPage(page);
    await loaded;

    await searchFromStart(page);
    // Within expect's 5 s, not the 30 s an engine may take
    await expectStationsReached(page);

    expect(warnings.join()).toContain('A helper of the browser engine stopped');
    expect(seen.stream).toBeGreaterThan(0);
    expect(seen.browser).toBe(0);
});

test('a damaged data file leaves the searches to the server', async ({ page }) => {
    const seen = watchSearches(page);
    await page.context().route('**/api/browser-data/*.bin', async route => {
        const response = await route.fetch();
        const file = await response.body();
        file[file.length - 1] ^= 1;
        // The body comes unzipped, so no encoding any more
        const headers = { ...response.headers() };
        delete headers['content-encoding'];
        delete headers['content-length'];
        await route.fulfill({ status: 200, headers, body: file });
    });
    const failed = page.waitForEvent('console', message => message.text().includes('its checksum is another'));
    await openPage(page);
    await failed;

    await searchFromStart(page);
    await expectStationsReached(page);

    expect(seen.stream).toBeGreaterThan(0);
    expect(seen.browser).toBe(0);
});

/** The downloads of timetable files by name from now on, the workers' included. */
function watchTimetableDownloads(page) {
    const downloads = [];
    page.on('request', request => {
        const path = new URL(request.url()).pathname;
        if (/^\/api\/browser-data\/./.test(path)) downloads.push(path);
    });
    return downloads;
}

/** Opens the page and answers what the engine said it loaded, once it has. */
async function loadedOnVisit(page, path = '/') {
    const loaded = engineLoaded(page);
    await openPage(page, path);
    return (await loaded).text();
}

/** The version of the kept timetable, null before one is kept: keeping goes on after the engine is ready. */
function keptVersion(page) {
    return page.evaluate(async () => {
        const [kept] = await (await caches.open('railradius-timetables')).keys();
        if (!kept) return null;
        return (await caches.match(kept)).headers.get('x-timetable-version');
    });
}

/**
 * Has the server list an update from the version 'earlier' at the path. Set up before the page opens: later it would
 * wait for the engine's helpers, which sleep between searches.
 */
function offerUpdate(page, path) {
    return page.context().route('**/api/browser-data', async route => {
        const response = await route.fetch();
        const server = await response.json();
        server.regions.forEach(region => { region.updates = [{ from: 'earlier', path }]; });
        await route.fulfill({ response, json: server });
    });
}

/** Changes what is kept: the file's last byte, or the version it says it is of. */
function changeKept(page, { damaged, version }) {
    return page.evaluate(async ({ damaged, version }) => {
        const cache = await caches.open('railradius-timetables');
        const [kept] = await cache.keys();
        const response = await cache.match(kept);
        const file = new Uint8Array(await response.arrayBuffer());
        const headers = new Headers(response.headers);
        if (damaged) file[file.length - 1] ^= 1;
        if (version) headers.set('x-timetable-version', version);
        await cache.put(kept, new Response(file, { headers }));
    }, { damaged, version });
}

test('a first visit keeps the timetable, and the next one downloads none', async ({ page }) => {
    const seen = watchSearches(page);
    const downloads = watchTimetableDownloads(page);
    expect(await loadedOnVisit(page)).not.toContain('file');
    expect(downloads).toEqual([expect.stringMatching(/\.bin$/)]);
    await expect.poll(() => keptVersion(page)).not.toBeNull();

    downloads.length = 0;
    expect(await loadedOnVisit(page)).toContain('from the kept file');

    expect(downloads).toEqual([]);
    await searchFromStart(page);
    await expectStationsReached(page);
    await openJourneyToDestination(page);
    expect(seen.browser).toBeGreaterThan(0);
    expect(seen.stream).toBe(0);
});

test('a browser that refuses storage loads the quick file on every visit', async ({ page }) => {
    const seen = watchSearches(page);
    // In the page and its worker alike
    await page.context().route('**/js/timetable-cache.js', async route => {
        const response = await route.fetch();
        const refused = `Object.defineProperty(globalThis, 'caches', { get() {
            throw new DOMException('no storage', 'SecurityError'); } });`;
        await route.fulfill({ response, body: refused + await response.text() });
    });

    expect(await loadedOnVisit(page)).not.toContain('file');
    expect(await loadedOnVisit(page)).not.toContain('file');

    await searchFromStart(page);
    await expectStationsReached(page);
    expect(seen.browser).toBeGreaterThan(0);
});

test('a damaged kept file is replaced by the quick file', async ({ page }) => {
    await loadedOnVisit(page);
    await expect.poll(() => keptVersion(page)).not.toBeNull();
    await changeKept(page, { damaged: true });

    expect(await loadedOnVisit(page)).not.toContain('file');

    // Kept anew
    await expect.poll(async () => await loadedOnVisit(page)).toContain('from the kept file');
});

// The mini data has one version only, so the update is made up: update.wasm refuses its bytes, and the stand-in for
// engine.js's update answers the file it is given, as the update of a week without changes would
for (const [what, stoodIn, how, downloaded] of [
    ['applies', true, 'from the updated file', ['update']],
    ['does not apply', false, null, ['update', 'bin']]
]) {
    test(`an update from the kept version that ${what} is followed by a kept timetable`, async ({ page }) => {
        const update = Buffer.from('made up');
        const path = `/api/browser-data/${createHash('sha256').update(update).digest('hex').slice(0, 16)}.update`;
        const downloads = watchTimetableDownloads(page);
        await page.context().route(`**${path}`, route => route.fulfill({ body: update }));
        await offerUpdate(page, path);
        if (stoodIn) {
            await page.context().route('**/engine/engine.js', async route => {
                const response = await route.fetch();
                const loader = await response.text();
                const real = 'export async function update(';
                expect(loader).toContain(real);
                await route.fulfill({ response, body: loader.replace(real, 'async function unused(')
                    + 'export async function update(updater, older) { return older; }' });
            });
        }
        await loadedOnVisit(page);
        await expect.poll(() => keptVersion(page)).not.toBeNull();
        const current = await keptVersion(page);
        await changeKept(page, { version: 'earlier' });
        downloads.length = 0;

        const loaded = await loadedOnVisit(page);

        if (how) expect(loaded).toContain(how);
        else expect(loaded).not.toContain('file');
        expect(downloads.map(name => name.split('.').at(-1))).toEqual(downloaded);
        await expect.poll(() => keptVersion(page)).toBe(current);
        await searchFromStart(page);
        await expectStationsReached(page);
    });
}

test('an update that never comes is given up for the quick file', async ({ page }) => {
    const seen = watchSearches(page);
    await page.clock.install();
    let askedFor;
    const asked = new Promise(resolve => { askedFor = resolve; });
    const path = '/api/browser-data/0000000000000000.update';
    // Never answered; the engine's worker asks, so the route is the context's
    await page.context().route(`**${path}`, () => askedFor());
    await offerUpdate(page, path);
    await loadedOnVisit(page);
    await expect.poll(() => keptVersion(page)).not.toBeNull();
    await changeKept(page, { version: 'earlier' });
    const givenUp = page.waitForEvent('console',
        message => message.text().includes('The timetable was not updated within'));
    const loaded = engineLoaded(page);
    await openPage(page);
    await asked;

    // UPDATE_TIMEOUT_MS (js/engine-rules.js)
    await page.clock.fastForward('00:30');
    await givenUp;

    expect((await loaded).text()).not.toContain('file');
    await searchFromStart(page);
    await expectStationsReached(page);
    expect(seen.browser).toBeGreaterThan(0);
});

test('a search the browser engine has outdated data for goes to the server', async ({ page }) => {
    const loaded = engineLoaded(page);
    const seen = watchSearches(page);
    let isOutdated = false;
    // Set up before the page opens: later it would wait for the engine's helpers, which sleep between searches
    await page.route('**/api/browser-data', async route => {
        const response = await route.fetch();
        const server = await response.json();
        await route.fulfill({ response, json: isOutdated ? { ...server, today: '2000-01-01' } : server });
    });
    await openPage(page);
    await loaded;
    // The engine is ready, but the server has loaded new data since: its search fails
    isOutdated = true;

    await searchFromStart(page);
    await expectStationsReached(page);
    await openJourneyToDestination(page);

    expect(seen.stream).toBeGreaterThan(0);
    expect(seen.browser).toBe(0);
});

test('a journey the server can\'t build from the browser\'s rides is asked of it by station', async ({ page }) => {
    await page.route('**/api/reachability/ride-journey', route => route.fulfill({ status: 500 }));
    const seen = watchSearches(page);
    const loaded = engineLoaded(page);
    await openPage(page);
    await loaded;
    await searchFromStart(page);
    await expectStationsReached(page);

    const fallback = page.waitForRequest(JOURNEY_URL);
    await openJourneyToDestination(page);

    const params = new URL((await fallback).url()).searchParams;
    expect(params.get('stationId')).toBe(START_ID);
    expect(params.get('targetId')).not.toBeNull();
    expect(seen.stream).toBe(0);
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

test('a journey that loads late does not replace the one picked after it', async ({ page }) => {
    await searchOnServer(page);
    await openPage(page);
    await searchFromStart(page);
    await expectStationsReached(page);
    await page.locator('#resultsSection').click();
    const release = await holdBack(page, JOURNEY_URL, { times: 1 });
    const lateRequest = page.waitForRequest(JOURNEY_URL);
    await page.locator('#resultListRows .result-row').filter({ hasNotText: DESTINATION }).first().click();
    await lateRequest;
    await page.locator('#resultListRows .result-row', { hasText: DESTINATION }).click();
    const destination = page.locator('#stationDetailsBody .journey-dest');
    await expect(destination).toContainText(DESTINATION);

    await release();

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
    const release = await holdBack(page, JOURNEY_URL, { times: 1 });
    const lateRequest = page.waitForRequest(JOURNEY_URL);
    await page.locator('#resultListRows .result-row').first().click();
    await lateRequest;
    await page.locator('#transferInput').fill('0');
    await page.locator('#calculateBtn').click();
    await release();

    await expect(page.locator('#resultList')).toBeVisible();
    await expect(page.locator('#stationDetailsBody')).toBeHidden();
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

/** The list that opened by itself holds the destination, whose journey opens. */
async function expectListedJourney(page) {
    await expect(page.locator('#mapNotice')).toBeVisible();
    await page.locator('#resultListRows .result-row', { hasText: DESTINATION }).click();
    await expect(page.locator('#stationDetailsBody .journey-dest')).toContainText(DESTINATION);
}

test('without the base map, a shared link lists what it reaches and opens a journey', async ({ page }) => {
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.route(BASE_MAP_URL, route => route.abort());

    await openForm(page, `/?from=${START_ID}&transfers=2`);

    await expect(page.locator('#mapNotice')).toContainText('The map can\'t be shown');
    await expectListedJourney(page);
    // The info button, which leads to the legal page, needs no map
    await page.locator('#aboutOpen').click();
    await expect(page.locator('#aboutPanel a[href="legal.html"]')).toBeVisible();
    await page.locator('#aboutClose').click();
    expect(errors).toEqual([]);
});

test('without WebGL the form still searches and lists the stations', async ({ page }) => {
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.addInitScript(() => { HTMLCanvasElement.prototype.getContext = () => null; });
    await openForm(page);
    await expect(page.locator('#mapNotice')).toBeVisible();
    const searched = page.waitForEvent('console', message => message.text().startsWith('Search done'));

    await searchFromStart(page);

    await searched;
    // The list says what the hint over the map would
    await expect(page.locator('#clickHint')).toBeHidden();
    await expectListedJourney(page);
    expect(errors).toEqual([]);
});

test('a search runs before the map is there, is listed when it stays away, and shows on it once it comes',
    async ({ page }) => {
        await page.clock.install();
        const sendBaseMap = await holdBack(page, BASE_MAP_URL);
        await openForm(page);
        await searchFromStart(page);
        await expectStationsReached(page);
        await expect(page.locator('#mapLoading')).toBeVisible();
        await expect(page.locator('#resultList')).toBeHidden();

        await page.clock.fastForward('00:20');
        await expect(page.locator('#resultList')).toBeVisible();
        await expect(page.locator('#mapNotice')).toBeVisible();

        await sendBaseMap();
        await expectMap(page);
        await expect(page.locator('.start-marker')).toBeVisible();
        await expect(page.locator('#mapNotice')).toBeHidden();
    });

test('when the base map never comes, the browser engine starts once the wait for the map is over', async ({ page }) => {
    const engineWorkers = [];
    page.on('worker', worker => {
        if (worker.url().endsWith('/engine-worker.js')) engineWorkers.push(worker);
    });
    await page.clock.install();
    await holdBack(page, BASE_MAP_URL);
    const loaded = engineLoaded(page);
    const searches = watchSearches(page);
    await openForm(page);
    // A map that may still come has the bandwidth to itself
    await page.waitForTimeout(1000);
    expect(engineWorkers).toHaveLength(0);

    await page.clock.fastForward('00:20');
    await loaded;
    await searchFromStart(page);

    await expectStationsReached(page);
    expect(searches).toEqual({ stream: 0, browser: 1 });
});

