// The dev login and the admin panel, whose modules load only then. No button that changes the server's data or sends
// mail is pressed; the debug switch is turned off again.
import { expect, test } from '@playwright/test';
import { openPage, START_NAME } from './helpers.js';

// The mini profile's default (application-mini.yml)
const TOKEN = process.env.RAILRADIUS_ADMIN_TOKEN ?? 'dev';
// The first network graph and landscape of a server take a while
const BUILD_TIMEOUT_MS = 30_000;

async function logIn(page, token) {
    await page.locator('#devToggle').click();
    await page.locator('#devToken').fill(token);
    await page.locator('#devToken').press('Enter');
}

test('a login the server refuses for another reason than the token shows its status', async ({ page }) => {
    await page.route('**/api/admin/debug/status', route => route.fulfill({ status: 429 }));
    await openPage(page);

    await logIn(page, TOKEN);

    await expect(page.locator('#devError')).toContainText('HTTP 429');
});

test('the dev login opens the admin panel, whose every tab loads', async ({ page }) => {
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await openPage(page);

    await logIn(page, `not ${TOKEN}`);
    await expect(page.locator('#devError')).toBeVisible();
    await page.locator('#devToggle').click();
    await logIn(page, TOKEN);
    await page.locator('#adminOpen').click();
    await expect(page.locator('#feedStorage')).toContainText('Zips:');

    await page.locator('[data-action="gtfsStats"]').click();
    await expect(page.locator('#adminOutput')).toContainText('{');
    await expect(page.locator('#adminOutput')).not.toHaveClass(/is-error/);

    const tab = name => page.locator(`#adminPanel [data-tab="${name}"]`).click();
    await tab('feeds');
    await expect(page.locator('#feedRows tr')).not.toHaveCount(0);
    await tab('alerts');
    await expect(page.locator('#alertRows tr')).not.toHaveCount(0);
    await tab('stations');
    await expect(page.locator('#sanitySummary')).toContainText(/Checked at the load|No load from the zips/);
    await tab('network');
    const graphStatus = page.locator('#networkGraphStatus');
    await expect(graphStatus).toContainText('links', { timeout: BUILD_TIMEOUT_MS });
    // A station's neighbourhood is laid out by a worker of its own, anew each time
    const station = page.locator('#networkGraphStation');
    for (let visit = 0; visit < 2; visit++) {
        await station.fill(START_NAME);
        await station.press('Enter');
        // Ends in the link count once it is drawn; while laid out, in the progress
        await expect(graphStatus).toHaveText(new RegExp(`^${START_NAME} and the .* links$`));
        await page.locator('#networkGraphClear').click();
        await expect(graphStatus).toContainText('Whole network');
    }
    await page.locator('[data-network-view="landscape"]').click();
    await expect(page.locator('#landscapeStatus')).toContainText('stations,', { timeout: BUILD_TIMEOUT_MS });

    await page.locator('#adminClose').click();
    await page.locator('#devToggle').click();
    await expect(page.locator('#adminOpen')).toBeHidden();
    expect(errors).toEqual([]);
});

test('the network graph survives failed reloads, an empty network and a reshow while loading', async ({ page }) => {
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    let asked = 0;
    let answer;
    await page.route('**/api/admin/debug/network', route => { asked++; return answer(route); });
    let release;
    const released = new Promise(resolve => { release = resolve; });
    answer = async route => { await released; await route.continue(); };
    await openPage(page);
    await logIn(page, TOKEN);
    await page.locator('#adminOpen').click();
    const tab = name => page.locator(`#adminPanel [data-tab="${name}"]`).click();
    await tab('network');
    await tab('feeds');
    await tab('network');
    release();
    const status = page.locator('#networkGraphStatus');
    await expect(status).toContainText('links', { timeout: BUILD_TIMEOUT_MS });
    expect(asked).toBe(1);

    await page.locator('#networkGraphStation').fill(START_NAME);
    await page.locator('#networkGraphStation').press('Enter');
    await expect(status).toHaveText(new RegExp(`^${START_NAME} and the .* links$`));
    answer = route => route.abort();
    const reload = page.locator('#networkGraphRefresh');
    for (let attempt = 0; attempt < 2; attempt++) {
        await reload.click();
        await expect(status).toContainText('failed to load');
        await expect(reload).toBeEnabled();
    }

    answer = route => route.fulfill({ json: { stations: [], connections: [] } });
    await reload.click();
    await expect(status).toHaveText('No stations are loaded.');
    await page.locator('#networkGraphWhole').click();
    expect(errors).toEqual([]);
});

test('the debug overlay shows every station while it is switched on', async ({ page }) => {
    await openPage(page);
    await logIn(page, TOKEN);
    await page.locator('#adminOpen').click();
    await page.locator('[data-action="debugOn"]').click();
    await expect(page.locator('#adminOutput')).toContainText('{');
    await page.locator('#adminClose').click();

    // The page asks for the switch every 2 s
    await expect(page.locator('#debugBannerText')).toContainText('stations in memory', { timeout: 10_000 });
    await page.locator('#debugClear').click();
    await expect(page.locator('#debugBanner')).toBeHidden();
});

test('a landscape whose map cannot be made says so', async ({ page }) => {
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    let release;
    const released = new Promise(resolve => { release = resolve; });
    await page.route('**/api/admin/debug/landscape', async route => { await released; await route.continue(); });
    await openPage(page);
    await logIn(page, TOKEN);
    await page.locator('#adminOpen').click();
    await page.locator('#adminPanel [data-tab="network"]').click();
    await page.locator('[data-network-view="landscape"]').click();
    // Built while its pane is hidden, so the map is made when it is shown again; without WebGL by then
    await page.locator('[data-network-view="graph"]').click();
    release();
    const status = page.locator('#landscapeStatus');
    await expect(status).toContainText('stations,', { timeout: BUILD_TIMEOUT_MS });
    await page.evaluate(() => { HTMLCanvasElement.prototype.getContext = () => null; });

    await page.locator('[data-network-view="landscape"]').click();

    await expect(status).toContainText('Landscape failed to load');
    expect(errors).toEqual([]);
});
