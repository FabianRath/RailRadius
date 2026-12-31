// The maps' label letters (#480): the page draws them from files of its own and asks the map host for none. The
// mini profile's names need no other letters than the Latin files hold.
import { expect, test } from '@playwright/test';
import { openPage } from './helpers.js';

const OWN_FILES = '**/vendor/v2/glyphs-1/*.bin';
const LATIN_FILES = ['core.bin', 'more.bin'];

/** The letter files asked for, our own by name, and whatever of them was asked of the map host. */
function watchLetters(page) {
    const asked = { own: [], host: [] };
    page.on('request', request => {
        const url = new URL(request.url());
        if (url.pathname.includes('/glyphs-')) asked.own.push(url.pathname.split('/').at(-1));
        if (url.pathname.startsWith('/fonts/')) asked.host.push(url.href);
    });
    return asked;
}

test('both maps draw their labels from the page\'s own files, each asked for once', async ({ page }) => {
    const asked = watchLetters(page);

    await openPage(page);
    await expect.poll(() => asked.own.toSorted()).toEqual(LATIN_FILES);
    await page.goto('/landscape');
    await expect.poll(() => asked.own.length).toBe(2 * LATIN_FILES.length);

    expect(asked.host).toEqual([]);
});

test('without the files the map comes all the same, and asks for them again when it is moved', async ({ page }) => {
    const asked = watchLetters(page);
    let failing = true;
    // Switched over instead of page.unroute, which now and then never returned while the page loaded
    await page.route(OWN_FILES, route => failing ? route.fulfill({ status: 503 }) : route.continue());

    await openPage(page);
    await expect.poll(() => asked.own.length).toBeGreaterThanOrEqual(LATIN_FILES.length);
    failing = false;
    const before = asked.own.length;
    const answered = page.waitForResponse(response => response.url().endsWith('/more.bin') && response.ok());
    await page.locator('.maplibregl-ctrl-zoom-in').click();

    await answered;
    expect(asked.own.length).toBeGreaterThan(before);
    expect(asked.host).toEqual([]);
});
