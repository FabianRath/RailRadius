// The dev login and the admin panel, whose modules load only then. No button that changes the server's data or sends
// mail is pressed; the debug switch is turned off again.
import { expect, test } from '@playwright/test';
import { openPage, START_NAME } from './helpers.js';

// The mini profile's default (application-mini.yml)
const TOKEN = process.env.RAILRADIUS_ADMIN_TOKEN ?? 'dev';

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

    await page.locator('#adminClose').click();
    await page.locator('#devToggle').click();
    await expect(page.locator('#adminOpen')).toBeHidden();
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
