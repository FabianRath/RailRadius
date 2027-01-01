// The graph page (#466) on the mini profile: its canvas can only be driven by where its stations are drawn, which the
// caption tells as a mouse moves over them.
import { expect, test } from '@playwright/test';
import { START_ID, START_NAME } from './helpers.js';

const OTHER_NAME = 'Alpha West';
// The search's map, engine, data and searches
const SEARCH_ONLY = /maplibre-gl\.mjs|^\/(engine|tiles)\/|engine-worker|^\/api\/(browser-data|reachability|station-labels)/;

/** Opens the graph at Alpha Central, and notes what the page asks for besides it. */
async function openGraph(page, path = `/graph?from=${START_ID}`) {
    const requests = [];
    page.on('request', request => requests.push(new URL(request.url()).pathname));
    await page.goto(path);
    await expect(page.locator('#graphCaption strong')).toHaveText(START_NAME);
    return requests;
}

/**
 * Where on the page a station other than the shown one (or the named one) is drawn, and its name: the one nearest the
 * middle, which stays in view and clear of what lies over the canvas when zoomed.
 */
async function findStation(page, wanted = null) {
    const found = await page.locator('#graphCanvas').evaluate((canvas, { wanted, shown }) => {
        const box = canvas.getBoundingClientRect();
        const caption = document.querySelector('#graphCaption');
        const offMiddle = ({ x, y }) => Math.hypot(x - box.left - box.width / 2, y - box.top - box.height / 2);
        let nearest = null;
        for (let y = box.top + 4; y < box.bottom; y += 8) {
            for (let x = box.left + 4; x < box.right; x += 8) {
                canvas.dispatchEvent(new PointerEvent('pointermove', { clientX: x, clientY: y, pointerType: 'mouse' }));
                const name = caption.querySelector('strong').textContent;
                const isSought = wanted ? name === wanted : name !== shown;
                if (isSought && (!nearest || offMiddle({ x, y }) < offMiddle(nearest))) nearest = { x, y, name };
            }
        }
        canvas.dispatchEvent(new PointerEvent('pointerleave'));
        return nearest;
    }, { wanted, shown: START_NAME });
    expect(found).not.toBeNull();
    return found;
}

test('the graph page shows a station and nothing of the search', async ({ page }) => {
    const requests = await openGraph(page);

    await expect(page).toHaveTitle('Network graph · RailRadius');
    await expect(page.locator('#graphCount')).toHaveText(/^[2-9]|\d{2,}$/);
    await expect(page.locator('#graphLegend li').first()).toContainText('Austria');
    await expect(page.locator('#searchInput')).toBeHidden();
    await expect(page.locator('#themeToggle')).toBeVisible();
    await expect(page.locator('#languageToggle')).toBeVisible();
    await expect(page.locator('#aboutOpen')).toBeVisible();
    // The search's own scripts come along, as the two pages are one; what they would load or ask for does not
    expect(requests.filter(path => SEARCH_ONLY.test(path))).toEqual([]);
});

test('the search page loads nothing of the graph', async ({ page }) => {
    const requests = [];
    page.on('request', request => requests.push(new URL(request.url()).pathname));
    await page.goto('/');
    await expect(page.locator('#calculateBtn')).toBeEnabled();

    expect(requests.filter(path => /graph|network|station-field/.test(path))).toEqual([]);
});

test('a click on a station moves to it, and the address follows', async ({ page }) => {
    await openGraph(page);
    const other = await findStation(page);

    await page.mouse.click(other.x, other.y);

    await expect(page.locator('#graphStation')).toHaveValue(other.name);
    await expect(page.locator('#graphCaption strong')).toHaveText(other.name);
    await expect(page).toHaveURL(/\/graph\?from=[a-z]+:/);
    await expect(page).not.toHaveURL(new RegExp(START_ID));
});

test('the station field and the stepper do what a click does, by keyboard', async ({ page }) => {
    await openGraph(page);
    const field = page.locator('#graphStation');

    await field.focus();
    await page.keyboard.type(OTHER_NAME);
    await expect(field).toHaveAttribute('aria-expanded', 'true');
    await page.keyboard.press('ArrowDown');
    await expect(field).toHaveAttribute('aria-activedescendant', 'graphStation-option-0');
    await page.keyboard.press('Enter');

    await expect(page.locator('#graphCaption strong')).toHaveText(OTHER_NAME);
    await expect(page).toHaveURL(/from=alpha:A4$/);
    await expect(field).toHaveAttribute('aria-expanded', 'false');
    await expect(field).toBeFocused();
    const before = await page.locator('#graphCount').textContent();
    await page.locator('#graphDepthMinus').press('Enter');
    await page.locator('#graphDepthMinus').press('Enter');
    await expect(page.locator('#graphDepth')).toHaveValue('1');
    await expect(page.locator('#graphDepthMinus')).toBeDisabled();
    await expect.poll(async () => Number(await page.locator('#graphCount').textContent()))
        .toBeLessThan(Number(before));
});

test('an unknown station is said to be, and the best-linked or example station shown', async ({ page }) => {
    await page.goto('/graph?from=alpha:nowhere');

    await expect(page.locator('#graphMessage')).toContainText('isn\'t in the graph');
    await expect(page.locator('#graphCaption strong')).not.toBeEmpty();
});

test('a failed request is said on the page', async ({ page }) => {
    await page.route('**/api/graph', route => route.abort());

    await page.goto('/graph');

    await expect(page.locator('#graphMessage')).toContainText('couldn\'t be loaded');
});

test('after the dev login on the search, the graph can colour by timetable feed', async ({ page }) => {
    await page.goto('/');
    await page.locator('#devToggle').click();
    // The mini profile's default (application-mini.yml)
    await page.locator('#devToken').fill(process.env.RAILRADIUS_ADMIN_TOKEN ?? 'dev');
    await page.locator('#devToken').press('Enter');
    await expect(page.locator('#adminOpen')).toBeVisible();
    await page.locator('#searchInput').fill(START_NAME);
    await page.locator(`#stationResults .station-item[data-id="${START_ID}"]`).click();
    await page.locator('.site-tab[data-goto="graph"]').click();
    await expect(page.locator('#graphCaption strong')).toHaveText(START_NAME);
    const legend = page.locator('#graphLegend');
    await expect(legend).toContainText('Austria');

    await page.locator('#graphFeeds').click();

    await expect(legend).toContainText('alpha');
    await expect(legend).not.toContainText('Austria');
    await expect(page.locator('#graphFeeds')).toHaveAttribute('aria-pressed', 'true');

    await page.locator('.site-tab[data-goto="search"]').click();
    await page.locator('#devToggle').click();
    await page.locator('.site-tab[data-goto="graph"]').click();

    await expect(page.locator('#graphFeeds')).toBeHidden();
    await expect(legend).toContainText('Austria');
});

test('without the dev login the graph offers no colours by feed', async ({ page }) => {
    await openGraph(page);

    await expect(page.locator('#graphFeeds')).toBeHidden();
});

/** Answers /api/graph/layout for the graph the server serves, its stations in a grid; `graph` names another one. */
async function offerLayout(page, graph = null) {
    await page.route('**/api/graph/layout', async route => {
        const served = await page.request.get('/api/graph');
        const { stations } = await served.json();
        const version = served.headers().etag.match(/[0-9a-f]{16}/)[0];
        const columns = Math.ceil(Math.sqrt(stations.length));
        const positions = stations.flatMap((_, i) => [100 * (i % columns), 100 * Math.floor(i / columns)]);
        await route.fulfill({ json: { graph: graph ?? version, positions } });
    });
}

test('the whole network shows every station, and a click leads back to one', async ({ page }) => {
    await offerLayout(page);
    const requests = [];
    page.on('request', request => requests.push(`${request.method()} ${new URL(request.url()).pathname}`));
    await openGraph(page);
    const count = page.locator('#graphCount');
    const caption = page.locator('#graphCaption strong');
    const button = page.locator('#graphWhole');
    const around = await count.textContent();
    await expect(button).toBeVisible();
    expect(requests).not.toContain('GET /api/graph/layout');

    await button.click();

    await expect(caption).toHaveText('Whole network');
    await expect(page).toHaveURL(/\/graph\?view=whole$/);
    await expect(page.locator('#graphStation')).toHaveValue('');
    const all = (await (await page.request.get('/api/graph')).json()).stations.length;
    await expect(count).toHaveText(String(all));

    const before = await findStation(page, OTHER_NAME);
    await page.mouse.move(before.x + 60, before.y + 60);
    await page.mouse.wheel(0, -200);
    const zoomed = await findStation(page, OTHER_NAME);
    expect(Math.hypot(zoomed.x - before.x, zoomed.y - before.y)).toBeGreaterThan(5);
    // The picture of the whole network follows a drag while the button is still down
    await page.mouse.move(zoomed.x, zoomed.y + 60);
    await page.mouse.down();
    await page.mouse.move(zoomed.x + 60, zoomed.y + 60, { steps: 4 });
    const panned = { x: zoomed.x + 60, y: zoomed.y };
    await expect.poll(() => page.locator('#graphCanvas').evaluate((canvas, { x, y }) => {
        const box = canvas.getBoundingClientRect();
        const ratio = canvas.width / box.width;
        return canvas.getContext('2d').getImageData((x - box.left) * ratio, (y - box.top) * ratio, 1, 1).data[3];
    }, panned)).toBe(255);
    await page.mouse.up();
    await page.mouse.click(panned.x, panned.y);

    await expect(caption).toHaveText(OTHER_NAME);
    await expect(page).toHaveURL(/from=alpha:A4$/);

    await button.click();
    await expect(caption).toHaveText('Whole network');
    await page.locator('#graphDepthMinus').click();

    await expect(caption).toHaveText(OTHER_NAME);
    await expect(page).toHaveURL(/from=alpha:A4$/);
    await expect(page.locator('#graphDepth')).toHaveValue('2');
    await expect(count).not.toHaveText(around);
    expect(requests.filter(request => request === 'GET /api/graph/layout')).toHaveLength(1);
});

test('a link to the whole network opens it, and the station field leads out of it', async ({ page }) => {
    await offerLayout(page);
    await page.goto('/graph?view=whole');
    await expect(page.locator('#graphCaption strong')).toHaveText('Whole network');
    await expect(page.locator('#graphWhole')).toBeVisible();

    await page.locator('#graphStation').fill(OTHER_NAME);
    await page.keyboard.press('Enter');

    await expect(page.locator('#graphCaption strong')).toHaveText(OTHER_NAME);
    await expect(page).toHaveURL(/from=alpha:A4$/);
});

test('without positions on the server there is no button', async ({ page }) => {
    await page.route('**/api/graph/layout', route => route.fulfill({ status: 404 }));
    const answered = page.waitForResponse('**/api/graph/layout');

    await openGraph(page);
    await (await answered).finished();

    await expect(page.locator('#graphWhole')).toBeHidden();
});

test('positions of other timetables are not drawn', async ({ page }) => {
    await offerLayout(page, '0000000000000000');
    await openGraph(page);

    await page.locator('#graphWhole').click();

    await expect(page.locator('#graphMessage')).toContainText('Reload the page');
    await expect(page.locator('#graphCaption strong')).toHaveText(START_NAME);
    await expect(page).toHaveURL(new RegExp(`from=${START_ID}$`));
});

test('a long legend shows the largest countries and opens to all of them', async ({ page }) => {
    const countries = ['AT', 'BE', 'CH', 'CZ', 'DE', 'DK', 'ES', 'FR'];
    await page.route('**/api/graph', route => route.fulfill({
        headers: { ETag: '"0123456789abcdef"' },
        json: {
            stations: countries.map((country, i) => [`alpha:A${i + 1}`, `Station ${i + 1}`, country]),
            links: countries.slice(1).flatMap((_, i) => [0, i + 1]),
        },
    }));
    await page.goto('/graph?from=alpha:A1');
    const entries = page.locator('#graphLegend li');
    const more = page.locator('#graphLegend button');
    await expect(entries).toHaveCount(6);
    await expect(more).toContainText('3 more countries');

    await more.press('Enter');

    await expect(entries).toHaveCount(9);
    await expect(more).toHaveText('Show fewer');
    await expect(more).toBeFocused();
    await expect(more).toHaveAttribute('aria-expanded', 'true');

    await more.press('Enter');
    await expect(entries).toHaveCount(6);
});

for (const [locale, width] of [['en-GB', 384], ['de-DE', 360]]) {
    test.describe(`the graph page on a ${width}px phone in ${locale}`, () => {
        test.use({ locale, viewport: { width, height: 660 }, hasTouch: true, isMobile: true });

        // #535
        test('has two cells in its bar and the legal link in the bottom right corner', async ({ page }) => {
            await openGraph(page);
            const boxOf = selector => page.locator(selector).boundingBox();

            const label = await boxOf('#graphDepthLabel');
            const stepper = await boxOf('.graph-bar .stepper');
            const links = await boxOf('.graph-bar .board-changes');
            const count = await boxOf('.graph-bar .board-count');
            expect(label.x + label.width).toBeLessThanOrEqual(stepper.x);
            expect(Math.abs(label.y + label.height / 2 - stepper.y - stepper.height / 2)).toBeLessThan(2);
            expect(stepper.x + stepper.width).toBeLessThanOrEqual(links.x + links.width);
            expect(count.x).toBe(links.x + links.width);
            expect(count.x + count.width).toBe(width);
            await expect(page.locator('.graph-bar .board-count')).toHaveCSS('border-left-width', '1px');

            const legend = await boxOf('#graphLegend');
            const caption = await boxOf('#graphCaption');
            const legal = await boxOf('.graph-legal');
            const view = await boxOf('.graph-view');
            expect([legend.x, legend.width]).toEqual([caption.x, caption.width]);
            expect(legal.y).toBeGreaterThanOrEqual(caption.y + caption.height);
            expect(legal.x + legal.width).toBe(view.x + view.width);
            expect(legal.y + legal.height).toBe(view.y + view.height);
        });
    });
}

for (const locale of ['en-GB', 'de-DE']) {
    test.describe(`the open legend on a small phone in ${locale}`, () => {
        test.use({ locale, viewport: { width: 360, height: 740 }, hasTouch: true, isMobile: true });

        test('leaves the legend and the legal link clear of the buttons in the corner', async ({ page }) => {
            const countries = ['AT', 'BE', 'CH', 'CZ', 'DE', 'DK', 'ES', 'FR', 'GB', 'HR', 'HU', 'IT', 'LU', 'NL',
                'NO', 'PL', 'PT', 'RO', 'SE', 'SI', 'SK', 'AL', 'BA', 'BG', 'BY', 'EE', 'FI', 'GR', 'IE', 'LT', 'LV',
                'MD', 'ME', 'MK', 'RS', 'RU', 'TR', 'UA', 'US', 'CA', 'MX', 'BR', 'AU', 'NZ', 'JP', 'CN', 'KR', 'IN'];
            await offerLayout(page);
            await page.route('**/api/graph', route => route.fulfill({
                headers: { ETag: '"0123456789abcdef"' },
                json: {
                    stations: countries.map((country, i) => [`alpha:A${i + 1}`,
                        `Station ${i + 1} with a name that takes two lines of the caption`, country]),
                    links: countries.slice(1).flatMap((_, i) => [0, i + 1]),
                },
            }));
            await page.goto('/graph?from=alpha:A1');
            await expect(page.locator('#graphWhole')).toBeVisible();
            await page.locator('#graphLegend button').click();

            for (const height of [740, 640]) {
                await page.setViewportSize({ width: 360, height });
                const covering = [await page.locator('#graphLegend').boundingBox(),
                    await page.locator('.graph-legal').boundingBox()];
                const buttons = await page.locator('.page[data-page="graph"] .page-tools button:visible').all();
                expect(buttons.length).toBeGreaterThanOrEqual(3);
                for (const button of buttons) {
                    const box = await button.boundingBox();
                    for (const part of covering) {
                        const apart = part.x >= box.x + box.width || box.x >= part.x + part.width
                            || part.y >= box.y + box.height || box.y >= part.y + part.height;
                        expect(apart, `at ${height}px`).toBe(true);
                    }
                }
            }
        });
    });
}

test.describe('on a phone', () => {
    test.use({ viewport: { width: 384, height: 660 }, hasTouch: true, isMobile: true });

    test('two fingers zoom around the point between them without moving, and a tap moves', async ({ page }) => {
        await openGraph(page);
        const other = await findStation(page);
        const canvas = await page.locator('#graphCanvas').boundingBox();
        const middle = { x: canvas.x + canvas.width / 2, y: canvas.y + canvas.height / 2 };
        const cdp = await page.context().newCDPSession(page);
        const touch = (type, spread) => cdp.send('Input.dispatchTouchEvent', {
            type,
            touchPoints: spread === null ? [] : [
                { x: middle.x - spread, y: middle.y, id: 1 }, { x: middle.x + spread, y: middle.y, id: 2 },
            ],
        });

        await touch('touchStart', 40);
        for (const spread of [45, 50, 55, 60]) await touch('touchMove', spread);
        await touch('touchEnd', null);

        await expect(page.locator('#graphCaption strong')).toHaveText(START_NAME);
        const zoomed = { x: middle.x + 1.5 * (other.x - middle.x), y: middle.y + 1.5 * (other.y - middle.y) };
        const there = await findStation(page, other.name);
        expect(Math.hypot(there.x - zoomed.x, there.y - zoomed.y)).toBeLessThan(20);

        await page.touchscreen.tap(zoomed.x, zoomed.y);

        await expect(page.locator('#graphCaption strong')).toHaveText(other.name);
    });

    // The field that has the focus keeps the phone's keyboard open
    test('Enter leaves the station field once it has found a station, not before', async ({ page }) => {
        await openGraph(page);
        const field = page.locator('#graphStation');

        await field.tap();
        await field.fill('Nowhere at all');
        await page.keyboard.press('Enter');
        await expect(field).toBeFocused();

        await field.fill(OTHER_NAME);
        await page.keyboard.press('Enter');

        await expect(page.locator('#graphCaption strong')).toHaveText(OTHER_NAME);
        await expect(field).not.toBeFocused();
    });
});

/** Whether a station is drawn within a mouse's reach of the point, which is not always on its dot. */
function drawnAt(canvas, point) {
    return canvas.evaluate((element, { x, y }) => {
        const { left, top, width } = element.getBoundingClientRect();
        const ratio = element.width / width;
        const around = element.getContext('2d')
            .getImageData((x - left - 10) * ratio, (y - top - 10) * ratio, 20 * ratio, 20 * ratio).data;
        return around.some((value, index) => index % 4 === 3 && value === 255);
    }, point);
}

test('a worker draws the whole network anew while it is still being dragged', async ({ page }) => {
    await offerLayout(page);
    await page.goto('/graph?view=whole');
    await expect(page.locator('#graphCaption strong')).toHaveText('Whole network');
    const station = await findStation(page, OTHER_NAME);
    const canvas = page.locator('#graphCanvas');
    const box = await canvas.boundingBox();
    // Beyond the canvas and the picture's margin, which is less than the canvas's height
    const out = box.x + box.width - station.x + box.height;
    // A corner without a station, which would dim the picture
    const start = { x: box.x + 20, y: box.y + 20 };
    await page.mouse.move(start.x, start.y);
    await page.mouse.down();
    await page.mouse.move(start.x + out, start.y, { steps: 8 });
    await page.mouse.up();
    await expect.poll(() => page.workers().some(worker => worker.url().includes('graph-picture-worker'))).toBe(true);
    // The picture of this view, which no longer has the station, is not told from outside
    await page.waitForTimeout(500);

    // Back in one drag, pressed at the other corner
    const other = box.x + box.width - 20;
    await page.mouse.move(other, start.y);
    await page.mouse.down();
    await page.mouse.move(other - out, start.y, { steps: 8 });

    await expect.poll(() => drawnAt(canvas, station)).toBe(true);
    await page.mouse.up();
});

test('where no worker can draw on a canvas, the picture of the whole network follows a drag', async ({ page }) => {
    await page.addInitScript(() => { delete window.OffscreenCanvas; });
    await offerLayout(page);
    await page.goto('/graph?view=whole');
    await expect(page.locator('#graphCaption strong')).toHaveText('Whole network');
    const station = await findStation(page, OTHER_NAME);
    const box = await page.locator('#graphCanvas').boundingBox();

    // From a corner without a station, which would dim the picture
    await page.mouse.move(box.x + 20, box.y + 20);
    await page.mouse.down();
    await page.mouse.move(box.x + 80, box.y + 20, { steps: 4 });

    await expect.poll(() => drawnAt(page.locator('#graphCanvas'), { x: station.x + 60, y: station.y })).toBe(true);
    await page.mouse.up();
    expect(page.workers().filter(worker => worker.url().includes('graph-picture-worker'))).toEqual([]);
});
