// The three pages' tabs (#467) on the mini profile. Switching is pressed with the raw mouse and touch screen, as
// click() waits until an animation is over and so would hide a click lost during the slide.
import { expect, test } from '@playwright/test';
import { expectStationsReached, openForm, openPage, pickStart, START_ID, START_NAME, STREAM_PATH } from './helpers.js';

const OTHER_NAME = 'Alpha West';
const PAUSES_MS = [30, 90, 180, 300];
const PHONE = { viewport: { width: 384, height: 660 }, hasTouch: true };

const tab = (page, name) => page.locator(`.site-tab[data-goto="${name}"]`);
const currentTab = page => page.locator('.site-tab[aria-current="page"]');
const shownPage = page => page.locator('.page:not([inert])');

async function expectPage(page, name) {
    await expect(shownPage(page)).toHaveAttribute('data-page', name);
    await expect(shownPage(page)).toHaveCount(1);
    await expect(currentTab(page)).toHaveAttribute('data-goto', name);
}

/** The landscape's files are ready: a server that has just started still builds them (404). */
test.beforeAll(async ({ request }) => {
    await expect.poll(async () => (await request.get('/api/landscape')).status(), { timeout: 60_000 }).toBe(200);
});

async function graphShows(page, station) {
    await expect(page.locator('#graphCaption strong')).toHaveText(station);
}

/** Presses the tabs one after the other, `pause` apart, without waiting for any slide. */
async function pressTabs(page, names, pause, press) {
    const places = [];
    for (const name of names) {
        const box = await tab(page, name).boundingBox();
        places.push([box.x + box.width / 2, box.y + box.height / 2]);
    }
    for (const [index, place] of places.entries()) {
        if (index > 0) await page.waitForTimeout(pause);
        await press(...place);
    }
}

const PATHS = { search: '/', landscape: '/landscape', graph: '/graph' };

/** A click while the browser takes the slide's pictures, which Chromium hands to the root element. */
async function expectPressDuringCaptureWins(page, press) {
    await pressTabs(page, ['search'], 0, press);
    await expectPage(page, 'search');
    await page.waitForTimeout(500);
    // Holds the pictures' moment open, as a busy machine does
    await page.evaluate(() => {
        const start = document.startViewTransition.bind(document);
        document.startViewTransition = show => {
            document.startViewTransition = start;
            return start(async () => {
                await new Promise(resolve => setTimeout(resolve, 400));
                show();
            });
        };
    });

    await pressTabs(page, ['graph', 'search'], 100, press);

    await page.waitForTimeout(1000);
    await expectPage(page, 'search');
}

async function expectLastPressWins(page, press) {
    // The first tab of each is where it starts, at rest
    const orders = [
        ['search', 'landscape', 'graph'], ['graph', 'search', 'landscape'], ['landscape', 'graph', 'search'],
        ['search', 'graph', 'search'],
    ];
    for (const pause of PAUSES_MS) {
        for (const [start, ...order] of orders) {
            const last = order.at(-1);
            await pressTabs(page, [start], 0, press);
            await expectPage(page, start);
            await page.waitForTimeout(500);

            await pressTabs(page, order, pause, press);

            await page.waitForTimeout(700);
            await expectPage(page, last);
            expect(new URL(page.url()).pathname, `${start} > ${order} after ${pause} ms`).toBe(PATHS[last]);
        }
    }
}

test('clicks in quick succession end on the page clicked last', async ({ page }) => {
    test.slow();
    await openForm(page);

    await expectPressDuringCaptureWins(page, (x, y) => page.mouse.click(x, y));
    await expectLastPressWins(page, (x, y) => page.mouse.click(x, y));
});

test.describe('on a phone', () => {
    test.use(PHONE);

    test('taps in quick succession end on the page tapped last', async ({ page }) => {
        test.slow();
        await openForm(page);

        await expectPressDuringCaptureWins(page, (x, y) => page.touchscreen.tap(x, y));
        await expectLastPressWins(page, (x, y) => page.touchscreen.tap(x, y));
    });

    test('the buttons lie over the shown page\'s view, not in the strip', async ({ page }) => {
        await openForm(page);
        await expect(page.locator('.page[data-page="search"] main #themeToggle')).toBeVisible();

        for (const name of ['landscape', 'graph']) {
            await tab(page, name).click();

            await expect(page.locator(`.page[data-page="${name}"] main #themeToggle`)).toBeVisible();
        }
    });
});

test('Back and Forward go through the pages without loading anew, each at its own address', async ({ page }) => {
    let loads = 0;
    page.on('load', () => loads++);
    await openPage(page, `/?from=${START_ID}&transfers=2`);
    await expectStationsReached(page);
    await tab(page, 'graph').click();
    await graphShows(page, START_NAME);
    await expect(page).toHaveURL(`/graph?from=${START_ID}`);
    await expect(page).toHaveTitle('Network graph · RailRadius');

    await page.goBack();
    await expectPage(page, 'search');
    await expect(page).toHaveURL(`/?from=${START_ID}&transfers=2`);
    await expect(page).toHaveTitle('RailRadius');
    await page.goForward();

    await expectPage(page, 'graph');
    await expect(page).toHaveURL(`/graph?from=${START_ID}`);
    await expect(tab(page, 'search')).toHaveAttribute('href', `/?from=${START_ID}&transfers=2`);
    expect(loads).toBe(1);
});

test('a search that ends behind another page keeps to its own address and is there on return', async ({ page }) => {
    await page.route('**/api/browser-data**', route => route.abort());
    // Not holdBack: WebKit never reports a stream's response as finished
    let answerSearch;
    const answered = new Promise(resolve => { answerSearch = resolve; });
    await page.route(`**${STREAM_PATH}**`, async route => {
        await answered;
        await route.continue();
    });
    await openPage(page);
    await pickStart(page);
    await page.locator('#calculateBtn').click();
    await tab(page, 'graph').click();
    await graphShows(page, START_NAME);
    const graphAddress = page.url();

    answerSearch();
    await expect(page.locator('#reachableCount')).toHaveText(/^[1-9]/);

    await expect(page).toHaveURL(graphAddress);
    // Kept its size, so the view was fitted to it
    expect(await page.locator('#map canvas').evaluate(canvas => canvas.clientWidth)).toBeGreaterThan(0);
    await tab(page, 'search').click();
    await expectStationsReached(page);
    await expect(page).toHaveURL(new RegExp(`/\\?from=${START_ID}`));
});

test('the station comes along to the landscape, and one picked there goes on to the graph', async (
    { page, browserName }
) => {
    // The landscape paints on an OffscreenCanvas, which Playwright's WebKit on Windows lacks (Safari has it)
    test.skip(browserName === 'webkit' && process.platform === 'win32', 'no OffscreenCanvas');
    // Busy enough in gtfs-mini to stand out on the landscape
    const busy = 'Germany Cologne';
    await openPage(page);
    await page.locator('#searchInput').fill(busy);
    await page.locator('#stationResults .station-item').first().click();

    await tab(page, 'landscape').click();

    await expect(page.locator('.station-hover')).toContainText(busy, { timeout: 30_000 });
    await expect(page).toHaveURL('/landscape?from=germany:GK');
    await page.locator('#landscapeStation').fill('Germany Hamburg');
    await page.locator('#landscapeStation').press('Enter');
    await tab(page, 'graph').click();
    await graphShows(page, 'Germany Hamburg');
});

test('the station the visitor picked comes along, and one picked there comes back, ready for Go', async ({ page }) => {
    let searches = 0;
    page.on('request', request => { if (request.url().includes('/api/reachability/')) searches++; });
    await openPage(page);
    await pickStart(page);

    await tab(page, 'graph').click();
    await graphShows(page, START_NAME);
    await page.locator('#graphStation').fill(OTHER_NAME);
    await page.locator('#graphStation').press('Enter');
    await graphShows(page, OTHER_NAME);
    await tab(page, 'search').click();

    await expect(page.locator('#searchInput')).toHaveValue(OTHER_NAME);
    await expect(page.locator('#calculateBtn')).toBeEnabled();
    expect(searches).toBe(0);
});

test('a page comes back as it was left unless another station came along since', async ({ page }) => {
    await openForm(page);
    await pickStart(page);
    await tab(page, 'graph').click();
    await graphShows(page, START_NAME);
    await page.locator('#graphDepthMinus').click();

    await tab(page, 'search').click();
    await tab(page, 'graph').click();

    await graphShows(page, START_NAME);
    await expect(page.locator('#graphDepth')).toHaveValue('2');
});

test.describe('in Austria', () => {
    test.use({ timezoneId: 'Europe/Vienna' });

    test('the example station stays on its page', async ({ page }) => {
        // The mini profile has no Krems Bahnhof, the search's example here, so its lookup gets Alpha West
        await page.route('**/api/stations/search?*', route => route.continue({
            url: route.request().url().replace('Krems%20Bahnhof', encodeURIComponent(OTHER_NAME))
        }), { times: 1 });
        await openPage(page);
        await expect(page.locator('#searchInput')).toHaveValue(OTHER_NAME);

        await tab(page, 'graph').click();

        await expect(page.locator('#graphCaption strong')).not.toBeEmpty();
        await expect(page.locator('#graphStation')).not.toHaveValue(OTHER_NAME);
    });
});

test('opened at the graph, the search starts at its tab\'s first click, at the station picked', async ({ page }) => {
    await page.goto('/graph');
    await expect(page.locator('#graphCaption strong')).not.toBeEmpty();
    await page.locator('#graphStation').fill(OTHER_NAME);
    await page.locator('#graphStation').press('Enter');
    await expect(page.locator('.maplibregl-canvas')).toHaveCount(0);

    await tab(page, 'search').click();

    await expect(page.locator('#searchInput')).toHaveValue(OTHER_NAME);
    await expect(page.locator('.maplibregl-ctrl-zoom-in')).toBeVisible({ timeout: 15_000 });
});

test('by keyboard the focus stays on the tab, and a hidden page takes none', async ({ page }) => {
    await openForm(page);

    await tab(page, 'graph').press('Enter');

    await expectPage(page, 'graph');
    await expect(tab(page, 'graph')).toBeFocused();
    for (let step = 0; step < 12; step++) {
        await page.keyboard.press('Tab');
        expect(await page.evaluate(() => Boolean(document.activeElement.closest('[inert]')))).toBe(false);
    }
});

test('a tab is a real link, which a modified click opens in a new tab', async ({ page, context }) => {
    await openForm(page);
    const opened = context.waitForEvent('page');

    await tab(page, 'graph').click({ modifiers: ['ControlOrMeta'] });

    await expect(await opened).toHaveURL('/graph');
    await expectPage(page, 'search');
});

test('without animations the page just changes', async ({ page }) => {
    await page.emulateMedia({ reducedMotion: 'reduce' });
    await openForm(page);

    await tab(page, 'graph').click();

    await expectPage(page, 'graph');
    expect(await page.evaluate(() => document.getAnimations()
        .filter(animation => animation.effect?.pseudoElement?.startsWith('::view-transition')).length)).toBe(0);
});

test('on a computer the other pages are loaded ahead once the search map is idle', async ({ page }) => {
    const graph = page.waitForRequest('**/api/graph');
    const heights = page.waitForRequest(request => /\/api\/landscape\/.+\.bin$/.test(request.url()));
    let workers = 0;
    page.on('worker', worker => { if (worker.url().includes('relief')) workers++; });

    await openPage(page);

    await Promise.all([graph, heights]);
    await expect(page.locator('.maplibregl-map')).toHaveCount(1);
    expect(workers).toBe(0);
});

test.describe('on a small screen', () => {
    test.use(PHONE);

    test('nothing is loaded ahead', async ({ page }) => {
        const asked = [];
        const ahead = /api\/(graph|landscape)|graph-page|landscape-page/;
        page.on('request', request => { if (ahead.test(request.url())) asked.push(request.url()); });

        await openPage(page);
        // Time for what a computer would load ahead by now
        await page.waitForTimeout(3000);

        expect(asked).toEqual([]);
    });
});
