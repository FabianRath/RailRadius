// The search form on a phone (#468): it folds into one line once a search has reached stations, and a tap opens it.
import { expect, test } from '@playwright/test';
import {
    expectMap, expectStationsReached, openForm, openPage, searchFromStart, searchOnServer, START_ID, START_NAME,
    STREAM_PATH
} from './helpers.js';

const PHONE = { width: 384, height: 660 };
const NARROWEST_PHONE = { width: 360, height: 640 };
const LINK = `/?from=${START_ID}&transfers=2`;
// What the owner's phone shows of the page above its keyboard (#534)
const ABOVE_KEYBOARD = 410;

const bar = page => page.locator('.page[data-page="search"] .board-bar');
const line = page => page.locator('#searchSummary');
const field = page => page.locator('#searchInput');

/** The share of the screen's height the map has. */
async function mapShare(page) {
    const { height } = await page.locator('.map-area').boundingBox();
    return height / page.viewportSize().height;
}

async function expectFolded(page) {
    await expect(line(page)).toBeVisible();
    await expect(line(page)).toHaveAttribute('aria-expanded', 'false');
    await expect(field(page)).toBeHidden();
}

async function expectOpen(page) {
    await expect(field(page)).toBeVisible();
    await expect(line(page)).toBeHidden();
}

/**
 * The list is one box with its field (#534): it starts on the field's bottom border, at its left edge and no narrower,
 * and the names stand under the typed text. It stays inside the screen, its first three above the keyboard.
 */
async function expectListUnderField(page, input, results) {
    await page.locator(input).fill('al');
    const options = page.locator(`${results} .station-item`);
    await expect(options.nth(2)).toBeVisible();
    const row = await page.locator(`.board-from-row:has(${input})`).boundingBox();
    const list = await page.locator(results).boundingBox();
    const third = await options.nth(2).boundingBox();
    const typed = await page.locator(input).boundingBox();
    const name = await options.first().locator('.station-name').boundingBox();
    expect(row.y + row.height - list.y).toBeGreaterThan(0);
    expect(row.y + row.height - list.y).toBeLessThanOrEqual(2);
    expect(Math.abs(list.x - row.x)).toBeLessThan(1);
    expect(list.width).toBeGreaterThan(row.width - 1);
    expect(Math.abs(name.x - typed.x)).toBeLessThanOrEqual(2);
    expect(list.x + list.width).toBeLessThanOrEqual(page.viewportSize().width);
    expect(third.y + third.height).toBeLessThanOrEqual(ABOVE_KEYBOARD);
}

test.describe('on a phone', () => {
    test.use({ viewport: PHONE, hasTouch: true, isMobile: true });

    test('the form folds after a search, opens on a tap and runs the next one', async ({ page }) => {
        await openPage(page);
        await expectOpen(page);
        const openShare = await mapShare(page);

        await searchFromStart(page);

        await expectStationsReached(page);
        await expectFolded(page);
        await expect(line(page)).toHaveText(new RegExp(`${START_NAME}\\s*2 changes`));
        await expect(line(page)).toHaveAccessibleName(`Change the search: ${START_NAME}, 2 changes`);
        expect(await mapShare(page)).toBeGreaterThan(Math.max(openShare, 0.85));
        // The map has heard of its new size
        await expect.poll(() => page.locator('#map canvas').evaluate(canvas => canvas.clientHeight
            - canvas.closest('#map').clientHeight)).toBe(0);

        await line(page).tap();
        await expectOpen(page);
        // No field has the focus, so the phone's keyboard stays away
        await expect(bar(page)).toBeFocused();

        await page.locator('#transferInput').fill('1');
        await page.locator('#maxJourneyTime').fill('8');
        await expectOpen(page);
        await page.locator('#calculateBtn').tap();

        await expectFolded(page);
        await expect(line(page)).toHaveText(new RegExp(`${START_NAME}\\s*1 change · 8h`));
    });

    test('the suggestions open right under the field, over the hint and the form', async ({ page }) => {
        await page.setViewportSize(NARROWEST_PHONE);
        await openForm(page);
        const hint = page.locator('#introHint');
        await expect(hint).toBeVisible();

        await expectListUnderField(page, '#searchInput', '#stationResults');
        await expect(hint).toBeHidden();

        // A tap beside the list closes it
        await page.touchscreen.tap(NARROWEST_PHONE.width / 2, NARROWEST_PHONE.height - 40);
        await expect(page.locator('#stationResults')).toBeEmpty();
        await expect(hint).toBeVisible();
    });

    for (const [path, input, results] of [
        ['/landscape', '#landscapeStation', '#landscapeResults'], ['/graph', '#graphStation', '#graphResults']
    ]) {
        test(`the suggestions of ${path} open right under its field too`, async ({ page }) => {
            await page.setViewportSize(NARROWEST_PHONE);
            await page.goto(path);
            await expect(page.locator(input)).toBeEnabled({ timeout: 15_000 });

            await expectListUnderField(page, input, results);
        });
    }

    test('the station count in the folded line still opens the list', async ({ page }) => {
        await openPage(page, LINK);
        await expectFolded(page);

        await page.locator('#resultsSection').tap();

        await expect(page.locator('#resultList')).toBeVisible();
        await page.locator('#stationDetailsMap').tap();
        await expectFolded(page);
    });

    test('a search from a shared link folds the form, in German too', async ({ browser }) => {
        const context = await browser.newContext({ viewport: NARROWEST_PHONE, hasTouch: true, locale: 'de-DE' });
        const page = await context.newPage();

        await openPage(page, `${LINK}&hours=8`);

        await expectFolded(page);
        await expect(line(page)).toHaveText(new RegExp(`${START_NAME}\\s*2 Umstiege · 8 h`));
        await expect(line(page)).toHaveAccessibleName(`Suche ändern: ${START_NAME}, 2 Umstiege · 8 h`);
        await context.close();
    });

    test('a long name is cut off, the changes and the count are not', async ({ page }) => {
        await page.setViewportSize(NARROWEST_PHONE);
        await openForm(page, LINK);
        await expectFolded(page);

        await page.locator('#searchSummaryName').evaluate(name => {
            name.textContent = 'Frankfurt am Main Flughafen Fernbahnhof Gleis 4';
        });

        const { height } = await bar(page).boundingBox();
        expect(height).toBeLessThan(64);
        for (const part of ['#searchSummaryDetails', '#resultsSection']) {
            const box = await page.locator(part).boundingBox();
            expect(box.x + box.width).toBeLessThanOrEqual(NARROWEST_PHONE.width);
        }
        expect(await page.locator('#searchSummaryDetails').evaluate(
            details => details.scrollWidth - details.clientWidth)).toBeLessThanOrEqual(0);
        expect(await page.locator('#searchSummaryName').evaluate(
            name => name.scrollWidth > name.clientWidth)).toBe(true);
    });

    test('a search that fails leaves the form open', async ({ page }) => {
        await searchOnServer(page);
        await page.route(`**${STREAM_PATH}**`, route => route.abort());
        await openPage(page);

        await searchFromStart(page);

        await expect(page.locator('#statusMessage')).toBeVisible();
        await expectOpen(page);
    });

    test('a search that reaches nothing leaves the form open', async ({ page }) => {
        await searchOnServer(page);
        await page.route(`**${STREAM_PATH}**`, route => route.fulfill({
            contentType: 'text/event-stream',
            body: 'event: done\ndata: {"total":0,"calculationTimeMs":1}\n\n'
        }));
        await openPage(page);

        await searchFromStart(page);

        await expect(page.locator('#reachableCount')).toHaveText('0');
        await expectOpen(page);
    });

    test('a station handed to the form opens it', async ({ page }) => {
        await openPage(page, LINK);
        await expectFolded(page);

        await page.evaluate(async () => {
            const { setStation } = await import('/js/search.js');
            setStation({ id: 'alpha:A4', name: 'Alpha West' });
        });

        await expectOpen(page);
        await expect(field(page)).toHaveValue('Alpha West');
    });

    test('a window widened past the phone\'s width shows the whole form, and narrowed again the line',
        async ({ page }) => {
            await openPage(page, LINK);
            await expectFolded(page);

            await page.setViewportSize({ width: 768, height: 660 });
            await expectOpen(page);
            await page.setViewportSize(PHONE);

            await expectFolded(page);
        });
});

test('at computer width the form does not fold', async ({ page }) => {
    await openForm(page);
    await expectMap(page);

    await searchFromStart(page);

    await expectStationsReached(page);
    await expectOpen(page);
});
