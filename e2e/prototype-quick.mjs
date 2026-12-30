// PROTOTYPE: node prototype-quick.mjs [variants]: [phone|webkit]: clicks a second page while the switch to the first still moves. Raw
// mouse events, as page.click() waits until the animation is over
import { chromium, webkit } from '@playwright/test';
const [variants = 'A', mode = 'desktop'] = process.argv.slice(2);
const phone = mode === 'phone';
const browser = mode === 'webkit' ? await webkit.launch()
    : await chromium.launch({ args: ['--use-angle=d3d11', '--ignore-gpu-blocklist'] });
const ORDER = [['landscape', 'graph'], ['graph', 'search'], ['landscape', 'search']];
await Promise.all([...variants].map(async variant => {
    const page = await browser.newPage({ viewport: phone ? { width: 384, height: 660 } : { width: 1440, height: 810 }, hasTouch: phone, locale: 'en-GB' });
    page.on('pageerror', error => console.log('WRONG page error', variant, error.message));
    await page.goto(`http://localhost:8085/?variant=${variant}&from=austria:Pat:49:1349&transfers=1`);
    if (mode === 'desktop') await page.waitForSelector('.pp-map.is-drawn', { state: 'attached', timeout: 20000 });
    await page.waitForTimeout(3000);
    console.log(mode, 'can slide:', await page.evaluate(() => typeof document.startViewTransition === 'function'));
    const press = place => phone ? page.touchscreen.tap(...place) : page.mouse.click(...place);
    for (const pause of [30, 90, 180, 300]) {
        for (const [first, second] of ORDER) {
            const from = await page.evaluate(() => document.body.dataset.page);
            if (from === first) continue;
            const middle = async name => {
                const box = await page.locator(`[data-goto="${name}"]`).boundingBox();
                return [box.x + box.width / 2, box.y + box.height / 2];
            };
            const places = [await middle(first), variant === 'E' ? null : await middle(second)];
            await press(places[0]);
            await page.waitForTimeout(pause);
            const hit = await page.evaluate(([x, y]) => document.elementFromPoint(x, y)?.className || document.elementFromPoint(x, y)?.tagName, places[1] ?? [0, 0]);
            if (!places[1]) places[1] = await middle(second);
            await press(places[1]);
            await page.waitForTimeout(1100);
            const at = await page.evaluate(() => document.body.dataset.page);
            console.log(at === second ? 'ok   ' : 'WRONG', mode, variant, `${from} > ${first} > ${second} after ${pause} ms: on ${at}, under the mouse: ${hit}`);
        }
    }
}));
await browser.close();
