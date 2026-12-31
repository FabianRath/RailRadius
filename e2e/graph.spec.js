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
});
