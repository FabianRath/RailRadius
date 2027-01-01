// The landscape page (#465) on the mini profile, whose stations in Europe give it a small terrain.
import { expect, test } from '@playwright/test';
import { BASE_MAP_URL, holdBack } from './helpers.js';

// Busy enough in gtfs-mini, and far from every other station
const NAME = 'Germany Cologne';
const ID = 'germany:GK';
const INFO_PATH = '/api/landscape';
// The search's rail tiles, station names, engine, data and searches, and the graph's modules besides the address it shares
const OTHER_PAGES = /^\/(engine|tiles\/(rail|names))\/|engine-worker|network-graph-canvas|graph-page\.js|^\/api\/(graph|browser-data|reachability|station-labels)/;

// A server that has just started still builds the files (404)
test.beforeAll(async ({ request }) => {
    await expect.poll(async () => (await request.get(INFO_PATH)).status(), { timeout: 60_000 }).toBe(200);
});

/** Waits for the first view, then for the full heights to have taken its place. */
async function openLandscape(page, path = '/landscape') {
    const painted = [];
    page.on('request', request => {
        const { pathname } = new URL(request.url());
        if (pathname.startsWith('/api/') && pathname.endsWith('.bin')) painted.push(pathname);
    });
    await page.goto(path);
    await expect(page.locator('#landscapeStation')).toBeEnabled({ timeout: 30_000 });
    await expect.poll(() => painted.length, { timeout: 30_000 }).toBe(2);
    return painted;
}

test('the page shows the coarse terrain and then the full one, and nothing of the other pages', async ({ page }) => {
    const requests = [];
    page.on('request', request => requests.push(new URL(request.url()).pathname));
    const info = await (await page.request.get(INFO_PATH)).json();

    const loaded = await openLandscape(page);

    expect(loaded).toEqual([info.coarse.path, info.full.path]);
    await expect(page).toHaveTitle('Landscape · RailRadius');
    await expect(page.locator('#landscapeStage canvas')).toBeVisible();
    await expect(page.locator('#landscapeCount')).toHaveText(/^[1-9]\d*$/);
    await expect(page.locator('#landscapeScale li')).toHaveCount(7);
    await expect(page.locator('#landscapeMessage')).toBeHidden();
    await expect(page.locator('.maplibregl-ctrl-attrib')).toContainText('Legal notice');
    await expect(page.locator('#themeToggle')).toBeVisible();
    await expect(page.locator('#searchInput')).toBeHidden();
    expect(requests.filter(path => OTHER_PAGES.test(path))).toEqual([]);
});

// On a phone, where nothing is loaded ahead
for (const path of ['/', '/graph']) {
    test(`nothing of the landscape loads at ${path}`, async ({ page }) => {
        await page.setViewportSize({ width: 384, height: 660 });
        const requests = [];
        page.on('request', request => requests.push(new URL(request.url()).pathname));
        await page.goto(path);
        await expect(page.locator(path === '/' ? '#calculateBtn' : '#graphCaption strong')).not.toBeEmpty();
        await page.waitForLoadState('networkidle');

        expect(requests.filter(request => /landscape|relief/.test(request))).toEqual([]);
    });
}

test('a station found by the field is flown to and named, and the address follows', async ({ page }) => {
    await openLandscape(page);

    await page.locator('#landscapeStation').fill(NAME);
    await page.keyboard.press('Enter');

    await expect(page.locator('.station-hover')).toHaveText(`${NAME}: 7 trains a day`);
    await expect(page).toHaveURL(new RegExp(`/landscape\\?from=${ID}$`));
});

/** Keeps the page's map in window.landscapeMap. */
async function exposeMap(page) {
    await page.route('**/js/map-landscape.js', async route => {
        const response = await route.fetch();
        const body = (await response.text()).replace('retryLettersOnMove(landscape);',
            'window.landscapeMap = landscape; $&');
        await route.fulfill({ response, body });
    });
}

test('the mountains follow the zoom while it runs, without the terrain being built anew', async ({ page }) => {
    await exposeMap(page);
    await openLandscape(page);

    // Below z6.2, where the mountains grow
    const frames = await page.evaluate(() => new Promise(resolve => {
        const map = window.landscapeMap;
        map.jumpTo({ zoom: 5.8 });
        const terrain = map.terrain;
        const seen = [];
        const look = () => {
            if (map.isZooming()) seen.push({ height: map.terrain.exaggeration, same: map.terrain === terrain });
        };
        map.on('render', look);
        map.once('zoomend', () => {
            map.off('render', look);
            resolve(seen);
        });
        map.easeTo({ zoom: 4.8, duration: 1000, essential: true });
    }));

    expect(frames.every(({ same }) => same)).toBe(true);
    // One height all along without following; a slow machine draws only a few frames
    expect(new Set(frames.map(({ height }) => height)).size).toBeGreaterThan(1);
    await page.locator('#landscapeSlider').fill('0');
    expect(await page.evaluate(() => window.landscapeMap.getTerrain())).toBeNull();
});

test('the button under the zoom buttons looks from above and back', async ({ page }) => {
    await exposeMap(page);
    await openLandscape(page);
    const button = page.locator('.maplibregl-ctrl-compass');
    const view = () => page.evaluate(() => [window.landscapeMap.getPitch(), window.landscapeMap.getBearing()]
        .map(Math.round));

    await expect(button).toHaveAccessibleName('View from above, north up');
    await button.click();
    await expect.poll(view).toEqual([0, 0]);
    await expect(button).toHaveAccessibleName('Tilt the view');
    await button.click();
    await expect.poll(view).toEqual([55, -12]);
    await expect(button).toHaveAttribute('title', 'View from above, north up');
    // A second press during the turn goes on from where it leads
    await button.click();
    await button.click();
    await expect.poll(view).toEqual([55, -12]);
});

test('an address with a station opens at it', async ({ page }) => {
    await openLandscape(page, `/landscape?from=${ID}`);

    await expect(page.locator('#landscapeStation')).toHaveValue(NAME);
    await expect(page.locator('.station-hover')).toContainText(NAME);
    await page.locator('#landscapeWhole').click();
    await expect(page.locator('.station-hover')).toBeHidden();
});

test('an unknown station is said to have no mountain', async ({ page }) => {
    await openLandscape(page, '/landscape?from=alpha:nowhere');

    await expect(page.locator('#landscapeMessage')).toContainText('has no mountain here');
    await expect(page.locator('.station-hover')).toBeHidden();
});

test('the relief does not wait for the base map, which joins it when its answer comes', async ({ page }) => {
    const tiles = [];
    page.on('request', request => {
        if (/^\/tiles\/base\/.+\.pbf$/.test(new URL(request.url()).pathname)) tiles.push(request.url());
    });
    const answer = await holdBack(page, BASE_MAP_URL);
    const credit = page.locator('.maplibregl-ctrl-attrib');

    await openLandscape(page);
    await expect(credit).not.toContainText('OpenStreetMap');
    expect(tiles).toEqual([]);

    await answer();

    await expect(credit).toContainText('OpenStreetMap');
    await expect.poll(() => tiles.length).toBeGreaterThan(0);
});

test('without the base map, or one of its tiles, the relief and its stations still work', async ({ page }) => {
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.route(BASE_MAP_URL, route => route.abort());
    await openLandscape(page, `/landscape?from=${ID}`);
    await expect(page.locator('.station-hover')).toContainText(NAME);
    await expect(page.locator('#landscapeMessage')).toBeHidden();
    await page.locator('#themeToggle').click();

    await page.unroute(BASE_MAP_URL);
    await page.route('**/tiles/base/*/**', route => route.fulfill({ status: 500 }));
    await openLandscape(page, `/landscape?from=${ID}`);
    await expect(page.locator('.station-hover')).toContainText(NAME);

    expect(errors).toEqual([]);
});

test('without the files the page says so', async ({ page }) => {
    await page.route(`**${INFO_PATH}`, route => route.fulfill({ status: 404 }));

    await page.goto('/landscape');

    await expect(page.locator('#landscapeMessage')).toContainText('ready yet');
    await expect(page.locator('.landscape-legal')).toBeVisible();
});

test('without WebGL the page says so', async ({ page }) => {
    await page.addInitScript(() => {
        const getContext = HTMLCanvasElement.prototype.getContext;
        HTMLCanvasElement.prototype.getContext = function (type, ...rest) {
            return type.startsWith('webgl') ? null : getContext.call(this, type, ...rest);
        };
    });

    await page.goto('/landscape');

    await expect(page.locator('#landscapeMessage')).toContainText('WebGL');
});

test('a theme switched while the page is open repaints it', async ({ page }) => {
    await openLandscape(page);
    // The middle of the map, clear of what lies over it
    const picture = () => page.screenshot({ clip: { x: 540, y: 320, width: 200, height: 200 } });
    const light = await picture();

    await page.locator('#themeToggle').click();

    await expect.poll(async () => light.equals(await picture())).toBe(false);
});

/** The middle of the map, once it has stopped changing: the workers have answered and the map has drawn it. */
async function settledPicture(page) {
    const take = () => page.screenshot({ clip: { x: 540, y: 320, width: 200, height: 200 } });
    let picture = await take();
    await expect.poll(async () => {
        await page.waitForTimeout(1000);
        const last = picture;
        picture = await take();
        return picture.equals(last);
    }, { timeout: 30_000 }).toBe(true);
    return picture;
}

// The relief is painted in the workers, which have to hear of a theme however far they are
for (const size of ['coarse', 'full']) {
    test(`a theme switched while the ${size} heights load ends up on the relief`, async ({ page }) => {
        const info = await (await page.request.get(INFO_PATH)).json();
        // Without the full heights the coarse relief stays, and no later worker paints over a wrong colour
        if (size === 'coarse') await page.route(`**${info.full.path}`, route => route.abort());
        const answer = await holdBack(page, `**${info[size].path}`);
        const asked = page.waitForRequest(`**${info[size].path}`);

        await page.goto('/landscape');
        // Its worker runs, and has the colours from before the switch
        await asked;
        await page.locator('#themeToggle').click();
        await answer();
        await expect(page.locator('#landscapeStation')).toBeEnabled({ timeout: 30_000 });
        const switched = await settledPicture(page);

        // The theme is kept, so this is the page as it looks when painted in it from the start
        await openLandscape(page);

        expect(switched.equals(await settledPicture(page))).toBe(true);
    });
}

test.describe('on a phone', () => {
    test.use({ viewport: { width: 384, height: 660 }, hasTouch: true, isMobile: true });

    // MapLibre hears a tap twice, which would tilt the view and take it back at once
    test('one tap on the button under the zoom buttons looks from above, the next one back', async ({ page }) => {
        await openLandscape(page);
        const button = page.locator('.maplibregl-ctrl-compass');

        await button.tap();
        await expect(button).toHaveAccessibleName('Tilt the view');
        await button.tap();
        await expect(button).toHaveAccessibleName('View from above, north up');
    });

    test('a tap names the station under the finger', async ({ page }) => {
        // Flat, so the station the view is centred on lies in the middle of the map
        await openLandscape(page, `/landscape?from=${ID}`);
        await expect(page.locator('.station-hover')).toContainText(NAME);
        await page.locator('#landscapeSlider').fill('0');
        await page.locator('#landscapeStation').fill('');
        const stage = await page.locator('#landscapeStage').boundingBox();
        const middle = { x: stage.x + stage.width / 2, y: stage.y + stage.height / 2 };

        await page.touchscreen.tap(middle.x, middle.y - 150);
        await expect(page.locator('.station-hover')).toBeHidden();
        // The flight ends some seconds after the field names the station
        await expect(async () => {
            await page.touchscreen.tap(middle.x, middle.y);
            await expect(page.locator('.station-hover')).toContainText(NAME, { timeout: 500 });
        }).toPass();
        await expect(page.locator('#landscapeStation')).toHaveValue(NAME);
    });

    test('Enter leaves the station field, so that the keyboard doesn\'t cover the map', async ({ page }) => {
        await openLandscape(page);
        const field = page.locator('#landscapeStation');

        await field.tap();
        await field.fill(NAME);
        await page.keyboard.press('Enter');

        await expect(page.locator('.station-hover')).toContainText(NAME);
        await expect(field).not.toBeFocused();
    });
});
