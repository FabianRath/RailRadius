// The journey on a phone (#404): a card at the foot of the map, a page over the whole screen, and what Back does.
import { expect, test } from '@playwright/test';
import {
    DESTINATION, dotPosition, expectStationsReached, openPage, placeOf, START_ID, START_NAME, watchMap
} from './helpers.js';

const PHONE = { width: 384, height: 660 };
const NARROWEST_PHONE = { width: 360, height: 640 };
const LINK = `/?from=${START_ID}&transfers=2`;

const panel = page => page.locator('#stationDetails');
const count = page => page.locator('#resultsSection');
const list = page => page.locator('#resultList');
const destinationRow = page => page.locator('#resultListRows .result-row', { hasText: DESTINATION });
const pageButton = page => page.locator('#stationDetailsPage');
const mapButton = page => page.locator('#stationDetailsMap');
const listButton = page => page.locator('#stationDetailsBack');
const closeButton = page => page.locator('#stationDetailsClose');
const table = page => page.locator('.journey-table');

async function expectOverScreen(page) {
    await expect.poll(() => panel(page).boundingBox()).toEqual({ x: 0, y: 0, ...page.viewportSize() });
    // Covered, so out of reach of a screen reader too
    for (const covered of ['.site-strip', '.page[data-page="search"] .board-bar', '.map-area']) {
        await expect(page.locator(covered).first()).toBeHidden();
    }
}

async function expectList(page) {
    await expect(list(page)).toBeVisible();
    await expectOverScreen(page);
}

async function expectJourneyPage(page) {
    await expect(table(page)).toBeVisible();
    await expect(pageButton(page)).toBeHidden();
    await expectOverScreen(page);
}

async function expectCard(page) {
    await expect(pageButton(page)).toBeVisible();
    await expect(table(page)).toBeHidden();
    await expect(count(page)).toBeVisible();
    const card = await panel(page).boundingBox();
    expect(card.y + card.height).toBe(page.viewportSize().height);
    // The map keeps more than the half of the screen
    const map = await page.locator('.map-area').boundingBox();
    expect(card.y - map.y).toBeGreaterThan(page.viewportSize().height / 2);
}

/** The map alone, at the history entry it had before any panel opened. */
async function expectMapAlone(page, entries) {
    await expect(panel(page)).toBeHidden();
    await expect(count(page)).toBeVisible();
    await expect.poll(() => page.evaluate(() => history.state)).toBeNull();
    if (entries) expect(await page.evaluate(() => history.length)).toBe(entries);
}

async function openCardFromList(page) {
    await count(page).tap();
    await destinationRow(page).tap();
    await expectCard(page);
}

test.describe('on a phone', () => {
    test.use({ viewport: PHONE, hasTouch: true, isMobile: true });

    test.beforeEach(async ({ page }) => {
        await openPage(page, LINK);
        await expectStationsReached(page);
    });

    test('a tapped station opens as a card under its whole journey, and its button the journey\'s page',
        async ({ page }) => {
            // The list's pick moves the map, which gives the test its map
            await watchMap(page);
            await count(page).tap();
            const key = await destinationRow(page).getAttribute('data-id');
            await destinationRow(page).tap();
            await closeButton(page).tap();
            await expectMapAlone(page);
            const farOut = await page.evaluate(() => {
                window.testMap.jumpTo({ zoom: window.testMap.getZoom() - 2 });
                return window.testMap.getZoom();
            });
            const dot = await dotPosition(page, DESTINATION, key);

            await page.touchscreen.tap(dot.x, dot.y);

            await expectCard(page);
            await expect(page.locator('.journey-dest')).toContainText(DESTINATION);
            await expect(page.locator('.journey-trains .train-badge')).toHaveCount(2);
            await expect(page.locator('.journey-note:visible')).toHaveCount(1);
            await expect(listButton(page)).toBeHidden();
            await expect.poll(() => page.evaluate(() => window.testMap.isMoving())).toBe(false);
            expect(await page.evaluate(() => window.testMap.getZoom())).toBeGreaterThan(farOut);
            const { y: cardTop } = await panel(page).boundingBox();
            const { y: mapTop } = await page.locator('.map-area').boundingBox();
            for (const name of [START_NAME, DESTINATION]) {
                const { longitude, latitude } = await placeOf(page, name);
                const y = mapTop + await page.evaluate(at => window.testMap.project(at).y, [longitude, latitude]);
                expect(y).toBeGreaterThan(mapTop);
                expect(y).toBeLessThan(cardTop);
            }
            // The map's credits are not covered either
            const credits = await page.locator('#map .maplibregl-ctrl-attrib').boundingBox();
            expect(credits.y + credits.height).toBeLessThanOrEqual(cardTop);

            await pageButton(page).tap();
            await expectJourneyPage(page);
            await expect(table(page).locator('.train-badge')).toHaveCount(2);
        });

    test('Back leads from the journey to its card, to the list it came from and to the map', async ({ page }) => {
        const address = page.url();
        await openCardFromList(page);
        await pageButton(page).tap();
        await expectJourneyPage(page);

        await page.goBack();
        await expectCard(page);
        await page.goBack();
        await expectList(page);
        await page.goBack();
        await expectMapAlone(page);
        expect(page.url()).toBe(address);

        await page.goForward();
        await expectList(page);
    });

    test('the buttons lead the same way and leave no step behind', async ({ page }) => {
        const entries = await page.evaluate(() => history.length);
        await openCardFromList(page);
        await pageButton(page).tap();
        await mapButton(page).tap();
        await expectCard(page);
        await expect.poll(() => page.evaluate(() => history.state.panel.view)).toBe('card');
        await listButton(page).tap();
        await expectList(page);
        await expect(destinationRow(page)).toBeFocused();
        await expect.poll(() => page.evaluate(() => history.state.panel.view)).toBe('list');
        await mapButton(page).tap();
        await expectMapAlone(page);

        await openCardFromList(page);
        await closeButton(page).tap();
        // Three steps lie ahead at most: nothing was added behind them
        await expectMapAlone(page, entries + 2);
    });

    test('a new search closes the card, and Back keeps the new search\'s address', async ({ page }) => {
        await openCardFromList(page);
        await page.locator('#searchSummary').tap();
        await page.locator('#transferInput').fill('1');
        await page.locator('#calculateBtn').tap();

        await expectStationsReached(page);
        await expectMapAlone(page);
        await expect(page).toHaveURL(/transfers=1/);
    });

    test('a card stays open while another page is shown', async ({ page }) => {
        await openCardFromList(page);
        await page.locator('.site-tab[data-goto="graph"]').tap();
        await expect(page.locator('.page[data-page="graph"]')).toBeVisible();

        await page.goBack();
        await expectCard(page);
        await page.goBack();
        await expectList(page);

        // By its tab the search gets a new entry, from which the card and its journey still work
        await destinationRow(page).tap();
        await page.locator('.site-tab[data-goto="graph"]').tap();
        await page.locator('.site-tab[data-goto="search"]').tap();
        await expectCard(page);
        await pageButton(page).tap();
        await expectJourneyPage(page);
        await page.goBack();
        await expectCard(page);
        await closeButton(page).tap();
        await expectMapAlone(page);
        await expect(page.locator('.page[data-page="search"]')).toBeVisible();
    });

    test('after a reload the map is there alone, and a station opens as before', async ({ page }) => {
        await openCardFromList(page);
        await page.reload();
        await expectStationsReached(page);
        await expectMapAlone(page);

        await openCardFromList(page);
        await page.goBack();
        await expectList(page);
    });

    test('held sideways the card\'s buttons are still in reach', async ({ page }) => {
        await page.setViewportSize({ width: 700, height: 330 });
        await count(page).tap();
        await destinationRow(page).tap();
        await pageButton(page).tap();
        await expectJourneyPage(page);
        await mapButton(page).tap();
        await closeButton(page).tap();
        await expectMapAlone(page);
    });

    test('widened past the phone\'s width the journey lies beside the map, with its table', async ({ page }) => {
        await openCardFromList(page);
        await page.setViewportSize({ width: 1000, height: 660 });

        await expect(table(page)).toBeVisible();
        await expect(pageButton(page)).toBeHidden();
        await closeButton(page).click();
        await expectMapAlone(page);
    });
});

test('the card fits the narrowest phone in German, with the longest buttons', async ({ browser }) => {
    const context = await browser.newContext({ viewport: NARROWEST_PHONE, hasTouch: true, locale: 'de-DE' });
    const page = await context.newPage();
    await openPage(page, LINK);
    await expectStationsReached(page);
    await openCardFromList(page);

    await expect(pageButton(page)).toHaveText('Verbindung anzeigen');
    for (const button of [pageButton(page), listButton(page), closeButton(page)]) {
        const box = await button.boundingBox();
        expect(box.height).toBeGreaterThanOrEqual(44);
        expect(box.x).toBeGreaterThanOrEqual(0);
        expect(box.x + box.width).toBeLessThanOrEqual(NARROWEST_PHONE.width);
        expect(await button.evaluate(element => element.scrollWidth - element.clientWidth)).toBeLessThanOrEqual(0);
    }
    await context.close();
});

test('at computer width a journey is no step of its own', async ({ page }) => {
    await openPage(page, LINK);
    await expectStationsReached(page);
    const entries = await page.evaluate(() => history.length);

    await count(page).click();
    await destinationRow(page).click();

    await expect(table(page)).toBeVisible();
    await expect(mapButton(page)).toBeHidden();
    await expect(pageButton(page)).toBeHidden();
    await expect(page.locator('.journey-trains')).toBeHidden();
    expect(await page.evaluate(() => [history.length, history.state])).toEqual([entries, null]);
});
