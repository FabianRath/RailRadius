// Where the map starts (#475): at the visitor's country, a shared link's at its result, so that it loads no tile of
// another place. And where it comes from (#482): the page's own server, and no other host.
import { expect, test } from '@playwright/test';
import { boundsOfCountries } from '../frontend/js/country-bounds.js';
import {
    expectMap, expectStationsReached, holdBack, openForm, openJourneyToDestination, openPage, searchFromStart,
    searchOnServer, START_ID, STREAM_PATH
} from './helpers.js';

// The covered countries whatever the server's data covers
const COVERED = ['DE', 'GB', 'JP'];
const COVERAGE_URL = '**/api/coverage';
const MAPLIBRE_URL = '**/maplibre-gl.mjs';
// A shared link's search finds these, in the north of Japan: far from any country's first view
const REACHED = [
    { stopId: 'x:1', stopName: 'Sapporo', latitude: 43.07, longitude: 141.35, transfers: 0, totalDurationMinutes: 60 },
    { stopId: 'x:2', stopName: 'Asahikawa', latitude: 43.76, longitude: 142.36, transfers: 0,
        totalDurationMinutes: 140 }
];
const LINK = `/?from=${START_ID}&transfers=2`;
// The mini profile's Alpha Central, where the search starts
const START_POINT = [13.4, 52.5];
// What map.js and fit-rules.js keep around the bounds they show, and how close they go
const PADDING_PX = 50;
const MAX_ZOOM = 12;

test.beforeEach(async ({ page }) => {
    await searchOnServer(page);
    await page.route(COVERAGE_URL, route => route.fulfill({ json: { countries: COVERED } }));
});

/** Has the server's stream answer a search with REACHED; the returned function lets it, if `held`. */
async function answerSearch(page, { held = false } = {}) {
    let release;
    const released = new Promise(resolve => { release = resolve; });
    if (!held) release();
    await page.route(`**${STREAM_PATH}**`, async route => {
        await released;
        await route.fulfill({
            contentType: 'text/event-stream',
            body: `event:stations\ndata:${JSON.stringify({ transfers: 0, others: REACHED })}\n\n`
                + `event:done\ndata:${JSON.stringify({ total: REACHED.length, calculationTimeMs: 1 })}\n\n`
        });
    });
    return release;
}

/** A point of the Web Mercator world of width and height 1. */
function project([longitude, latitude]) {
    const sine = Math.sin(latitude * Math.PI / 180);
    return [(longitude + 180) / 360, 0.5 - Math.log((1 + sine) / (1 - sine)) / (4 * Math.PI)];
}

/** The URL of every request the page and its workers make from now on; the list grows with the requests. */
function watchRequests(page) {
    const asked = [];
    page.context().on('request', request => asked.push(new URL(request.url())));
    return asked;
}

/** "z/x/y" of every tile a map of this size shows when fitted to the bounds. */
async function tilesOfView(page, [southWest, northEast]) {
    const { width, height } = await page.locator('#map').boundingBox();
    const [west, south] = project(southWest);
    const [east, north] = project(northEast);
    // The world is 512 px wide at zoom 0, as a tile is
    const zoom = Math.min(MAX_ZOOM, Math.log2(Math.min((width - 2 * PADDING_PX) / (east - west),
        (height - 2 * PADDING_PX) / (south - north)) / 512));
    const world = 512 * 2 ** zoom;
    // Beyond the file's last level its tiles are stretched
    const { maxzoom } = await (await page.request.get('/tiles/base/tiles.json')).json();
    const z = Math.min(maxzoom, Math.floor(zoom));
    const range = (centre, halfSize) => {
        const first = Math.floor((centre - halfSize) * 2 ** z);
        const last = Math.floor((centre + halfSize) * 2 ** z);
        return Array.from({ length: last - first + 1 }, (_, i) => first + i);
    };
    return range((west + east) / 2, width / 2 / world)
        .flatMap(x => range((south + north) / 2, height / 2 / world).map(y => `${z}/${x}/${y}`));
}

/** The requests that leave the page's own server. */
function elsewhere(asked, host) {
    return asked.filter(url => url.protocol.startsWith('http') && url.host !== host).map(String);
}

function tilesAsked(asked) {
    return asked.flatMap(url => url.pathname.match(/^\/tiles\/base\/\w+\/(\d+\/\d+\/\d+)\.pbf$/)?.[1] ?? []);
}

/** The map has its tiles of the bounds, and has asked for none of another view. */
async function expectOnlyViewOf(page, asked, bounds) {
    const shown = await tilesOfView(page, bounds);
    await expect.poll(() => tilesAsked(asked).length).toBeGreaterThan(0);
    await page.waitForLoadState('networkidle');
    expect(tilesAsked(asked).filter(tile => !shown.includes(tile))).toEqual([]);
}

/** Whether any tile of the bounds' view has been asked for. */
async function hasAskedFor(page, asked, bounds) {
    const shown = await tilesOfView(page, bounds);
    return tilesAsked(asked).some(tile => shown.includes(tile));
}

function boundsOf(points) {
    const longitudes = points.map(([longitude]) => longitude);
    const latitudes = points.map(([, latitude]) => latitude);
    return [[Math.min(...longitudes), Math.min(...latitudes)], [Math.max(...longitudes), Math.max(...latitudes)]];
}

const RESULT_BOUNDS = boundsOf([START_POINT, ...REACHED.map(s => [s.longitude, s.latitude])]);
const JAPAN = boundsOfCountries(['JP']);

test('the search page asks no other host for anything', async ({ page }) => {
    const asked = watchRequests(page);

    await openPage(page);
    await searchFromStart(page);
    await expectStationsReached(page);
    await openJourneyToDestination(page);
    await page.waitForLoadState('networkidle');

    expect(tilesAsked(asked)).not.toEqual([]);
    const { host } = new URL(page.url());
    expect(elsewhere(asked, host)).toEqual([]);
});

// What each page shows once it is there: its map of our own tiles, its stations on the relief, its graph
const PAGES = [
    ['/', page => expectMap(page)],
    ['/landscape', async (page, asked) => {
        await expect(page.locator('#landscapeStation')).toBeEnabled({ timeout: 30_000 });
        await expect.poll(() => tilesAsked(asked)).not.toEqual([]);
        await expect(page.locator('.maplibregl-ctrl-attrib')).toContainText('OpenStreetMap');
    }],
    ['/graph', page => expect(page.locator('#graphCaption strong')).not.toBeEmpty()]
];

test('with every other host blocked, all three pages work', async ({ page, baseURL }) => {
    const { host } = new URL(baseURL);
    await page.context().route(url => url.host !== host, route => route.abort());
    // A server that has just started still builds the landscape's files (404)
    await expect.poll(async () => (await page.request.get('/api/landscape')).status(), { timeout: 60_000 }).toBe(200);
    const asked = watchRequests(page);

    for (const [path, expectPage] of PAGES) {
        asked.length = 0;
        await page.goto(path);
        await expectPage(page, asked);
        await page.waitForLoadState('networkidle');
        expect(elsewhere(asked, host), path).toEqual([]);
    }
});

test('zoomed in beyond the tiles the server has, the map stretches its last ones', async ({ page }) => {
    const asked = watchRequests(page);
    const missed = [];
    page.context().on('response', response => {
        if (response.url().includes('/tiles/') && response.status() >= 400) missed.push(response.url());
    });
    await openPage(page);
    const { maxzoom } = await (await page.request.get('/tiles/base/tiles.json')).json();
    const zoomIn = page.locator('.maplibregl-ctrl-zoom-in');

    for (let step = 0; step <= maxzoom; step++) {
        await zoomIn.click();
        await page.waitForLoadState('networkidle');
    }

    await expect.poll(() => tilesAsked(asked).some(tile => tile.startsWith(`${maxzoom}/`))).toBe(true);
    expect(tilesAsked(asked).filter(tile => Number(tile.split('/')[0]) > maxzoom)).toEqual([]);
    expect(missed).toEqual([]);
});

for (const [timeZone, country] of [['Europe/Berlin', 'DE'], ['Europe/London', 'GB'], ['Asia/Tokyo', 'JP']]) {
    test.describe(`in ${timeZone}`, () => {
        test.use({ timezoneId: timeZone });

        test('the map starts at the visitor\'s country and loads nothing else', async ({ page }) => {
            const asked = watchRequests(page);

            await openPage(page);

            await expectOnlyViewOf(page, asked, boundsOfCountries([country]));
        });
    });
}

test.describe('in Tokyo', () => {
    test.use({ timezoneId: 'Asia/Tokyo' });

    test('a shared link\'s map starts at its result and loads nothing else', async ({ page }) => {
        const asked = watchRequests(page);
        await answerSearch(page);

        await openPage(page, LINK);

        await expectStationsReached(page);
        await expectOnlyViewOf(page, asked, RESULT_BOUNDS);
    });

    test('a link\'s map whose result is late starts without it and moves to it then', async ({ page }) => {
        const asked = watchRequests(page);
        const answer = await answerSearch(page, { held: true });
        await openPage(page, LINK);
        expect(await hasAskedFor(page, asked, RESULT_BOUNDS)).toBe(false);

        answer();

        await expectStationsReached(page);
        await expect.poll(() => hasAskedFor(page, asked, RESULT_BOUNDS)).toBe(true);
    });

    test('a map that MapLibre brings after the result starts at it', async ({ page }) => {
        const asked = watchRequests(page);
        await answerSearch(page);
        const sendMapLibre = await holdBack(page, MAPLIBRE_URL);
        await openForm(page);
        await searchFromStart(page);
        await expectStationsReached(page);

        await sendMapLibre();

        await expectMap(page);
        await expectOnlyViewOf(page, asked, RESULT_BOUNDS);
    });

    test('a late coverage answer moves the map that started without it', async ({ page }) => {
        const asked = watchRequests(page);
        const answerCoverage = await holdBack(page, COVERAGE_URL);
        await openPage(page);
        expect(await hasAskedFor(page, asked, JAPAN)).toBe(false);

        await answerCoverage();

        await expect.poll(() => hasAskedFor(page, asked, JAPAN)).toBe(true);
    });

    test('a late coverage answer leaves a map the visitor has zoomed where it is', async ({ page }) => {
        const asked = watchRequests(page);
        const answerCoverage = await holdBack(page, COVERAGE_URL);
        await openPage(page);
        await page.locator('.maplibregl-ctrl-zoom-in').click();

        await answerCoverage();

        await page.waitForLoadState('networkidle');
        expect(await hasAskedFor(page, asked, JAPAN)).toBe(false);
    });

    test('a late coverage answer leaves a map a search has moved where it is', async ({ page }) => {
        const asked = watchRequests(page);
        await answerSearch(page);
        const answerCoverage = await holdBack(page, COVERAGE_URL);
        await openPage(page);
        await searchFromStart(page);
        await expectStationsReached(page);
        await expect.poll(() => hasAskedFor(page, asked, RESULT_BOUNDS)).toBe(true);
        await answerCoverage();

        await page.waitForLoadState('networkidle');
        expect(await hasAskedFor(page, asked, JAPAN)).toBe(false);
    });

    test('after a failed coverage request the map starts at once, at the default view', async ({ page }) => {
        // The wait for a first view (map.js) never ends here, so a map that appears did not sit it out
        await page.addInitScript(() => {
            const setLater = window.setTimeout;
            window.setTimeout = (call, ms, ...rest) => ms === 2000 ? 0 : setLater(call, ms, ...rest);
        });
        await page.route(COVERAGE_URL, route => route.abort());

        await openPage(page);
    });
});
