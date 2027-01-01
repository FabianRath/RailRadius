// The legal page is two taps from every page: the info button, then the link at the head of its panel (#535).
import { expect, test } from '@playwright/test';

test.use({ viewport: { width: 360, height: 640 }, hasTouch: true, isMobile: true });

const PAGE_PATHS = ['/', '/landscape', '/graph'];

for (const path of PAGE_PATHS) {
    test(`${path} leads to the legal page in two taps, the link in view on both tabs`, async ({ page }) => {
        await page.goto(path);
        const link = page.locator('#aboutPanel a[href="legal.html"]');
        await page.locator('#aboutOpen').tap();

        await expect(link).toBeInViewport({ ratio: 1 });
        await page.locator('.dialog-tab[data-tab="sources"]').tap();
        await expect(link).toBeInViewport({ ratio: 1 });
        await link.tap();

        await expect(page).toHaveURL(/\/legal\.html$/);
    });

    test(`${path} leads to the legal page by keyboard`, async ({ page }) => {
        await page.goto(path);
        const link = page.locator('#aboutPanel a[href="legal.html"]');
        await page.locator('#aboutOpen').press('Enter');
        // The panel opens with the focus on its close button
        await page.keyboard.press('Tab');
        await expect(link).toBeFocused();
        await page.keyboard.press('Enter');

        await expect(page).toHaveURL(/\/legal\.html$/);
    });
}

for (const [locale, name] of [
    ['en-GB', 'About, legal notice and privacy'], ['de-DE', 'Info, Impressum und Datenschutz']
]) {
    test.describe(`in ${locale}`, () => {
        test.use({ locale });

        test('the info button says what it leads to', async ({ page }) => {
            await page.goto('/graph');
            const button = page.locator('#aboutOpen');

            await expect(button).toHaveAccessibleName(name);
            await expect(button).toHaveAttribute('title', name);
        });
    });
}
