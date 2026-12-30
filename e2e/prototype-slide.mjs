// PROTOTYPE: node prototype-slide.mjs <folder>: A's slide, quick switching and the station that comes along
import { chromium } from '@playwright/test';
const folder = process.argv[2];
const browser = await chromium.launch({ args: ['--use-angle=d3d11', '--ignore-gpu-blocklist'] });
const check = (what, got, want) => console.log(got === want ? 'ok   ' : 'WRONG', what, got === want ? '' : `got ${got}, want ${want}`);
const open = async (query, { phone = false, options = {} } = {}) => {
    const page = await browser.newPage({ viewport: phone ? { width: 384, height: 660 } : { width: 1440, height: 810 }, hasTouch: phone, locale: 'en-GB', ...options });
    page.on('pageerror', error => console.log('WRONG page error', query, error.message));
    page.on('console', message => { if (message.type() === 'error') console.log('WRONG console', message.text()); });
    await page.goto('http://localhost:8085/?variant=A' + query);
    return page;
};
const ready = page => page.waitForFunction(() => !document.getElementById('resultsSection').disabled, null, { timeout: 30000 });
const drawn = page => page.waitForSelector('.pp-map.is-drawn', { state: 'attached', timeout: 20000 });
const state = page => page.evaluate(() => `${document.body.dataset.page} ${new URLSearchParams(location.search).get('page') ?? 'search'} ${document.querySelector('[data-goto][aria-current]').dataset.goto}`);
const field = (page, name) => page.inputValue(`.pp-bar-${name} .station-search-input`);
const LINK = '&from=austria:Pat:49:1349&transfers=1';
await Promise.all([
    (async () => {
        const page = await open(LINK); await ready(page); await drawn(page); await page.waitForTimeout(1500);
        // Halfway through the slide, held there, as a picture takes longer than the slide
        await page.click('[data-goto="landscape"]');
        await page.waitForFunction(() => document.getAnimations().some(a => a.animationName === 'pp-from-right'));
        await page.evaluate(() => document.getAnimations().forEach(a => { a.pause(); a.currentTime = 150; }));
        await page.screenshot({ path: `${folder}/slide-middle.png` });
        await page.evaluate(() => document.getAnimations().forEach(a => a.finish()));
        await page.waitForTimeout(3500);
        check('landscape opens at the searched station', await field(page, 'landscape'), 'Wien Hauptbahnhof');
        await page.screenshot({ path: `${folder}/slide-landscape.png` });
        const input = page.locator('.pp-bar-landscape .station-search-input'); await input.fill('zürich hb'); await page.waitForTimeout(400); await input.press('Enter'); await page.waitForTimeout(600);
        await page.click('[data-goto="graph"]'); await page.waitForTimeout(1500);
        check('graph opens at the station picked on the landscape', await field(page, 'graph'), 'Zürich HB');
        await page.screenshot({ path: `${folder}/slide-graph.png` });
        await page.click('.pp-bar-graph .board-go'); await page.waitForTimeout(300);
        await page.click('[data-goto="search"]'); await page.waitForTimeout(700);
        check('search is filled with it', await page.inputValue('#searchInput'), 'Zurich HB');
        await page.click('[data-goto="graph"]'); await page.waitForTimeout(700);
        check('the whole network stays when coming back', await field(page, 'graph'), '');
        await page.click('[data-goto="search"]'); await page.waitForTimeout(700);
        await page.click('#calculateBtn'); await page.waitForTimeout(1500);
        check('Go searches from it', new URL(page.url()).searchParams.get('from').split(':')[0], 'switzerland');
    })(),
    (async () => {
        const page = await open(LINK); await ready(page); await drawn(page); await page.waitForTimeout(1500);
        for (const name of ['landscape', 'graph', 'search', 'graph', 'landscape']) {
            // Raw, as page.click() waits until the slide is over
            const box = await page.locator(`[data-goto="${name}"]`).boundingBox();
            await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2);
            await page.waitForTimeout(60);
        }
        await page.waitForTimeout(1200);
        check('five quick clicks end on the last', await state(page), 'landscape landscape landscape');
        await page.evaluate(() => { history.back(); setTimeout(() => history.back(), 40); setTimeout(() => history.back(), 80); });
        await page.waitForTimeout(1500);
        check('three quick steps back', await state(page), 'graph graph graph');
        await page.goBack(); await page.waitForTimeout(800);
        check('and one more', await state(page), 'landscape landscape landscape');
        const waits = await page.evaluate(async () => {
            const tab = name => document.querySelector(`[data-goto="${name}"]`);
            const times = [];
            for (const pause of [50, 150, 250]) {
                tab('search').click();
                await new Promise(resolve => setTimeout(resolve, 900));
                tab('landscape').click();
                await new Promise(resolve => setTimeout(resolve, pause));
                const clicked = performance.now();
                tab('graph').click();
                while (document.body.dataset.page !== 'graph') await new Promise(requestAnimationFrame);
                times.push(Math.round(performance.now() - clicked));
                await new Promise(resolve => setTimeout(resolve, 700));
            }
            return times;
        });
        console.log('      second click during the slide: next page starts after', waits.join(', '), 'ms');
    })(),
    (async () => {
        const page = await open(''); await page.waitForFunction(() => document.getElementById('searchInput').value !== '', null, { timeout: 20000 }); await drawn(page);
        const width = () => page.evaluate(() => [...document.querySelectorAll('.pp-mast-tab')].map(t => Math.round(t.getBoundingClientRect().left)).join());
        const before = await width();
        await page.click('[data-goto="landscape"]'); await page.waitForTimeout(1200);
        check('the example station does not come along', await field(page, 'landscape'), '');
        check('tabs stand still', await width(), before);
    })(),
    (async () => {
        const page = await open(LINK, { options: { reducedMotion: 'reduce' } }); await ready(page); await drawn(page);
        await page.click('[data-goto="graph"]'); await page.waitForTimeout(100);
        check('no slide with reduced motion', await page.evaluate(() => document.getAnimations().filter(a => a.animationName?.startsWith('pp-')).length), 0);
        check('page is there', await state(page), 'graph graph graph');
    })(),
    (async () => {
        const page = await open(LINK, { phone: true }); await ready(page); await page.waitForTimeout(1000);
        const folded = () => page.evaluate(() => document.querySelector('.board-bar').classList.contains('is-folded'));
        check('phone: form folded after the search', await folded(), true);
        await page.click('[data-goto="landscape"]'); await drawn(page); await page.waitForTimeout(2600);
        check('phone: landscape at the station', await field(page, 'landscape'), 'Wien Hauptbahnhof');
        await page.screenshot({ path: `${folder}/slide-phone.png` });
        const input = page.locator('.pp-bar-landscape .station-search-input'); await input.fill('graz'); await page.waitForTimeout(400); await input.press('Enter');
        await page.click('[data-goto="search"]'); await page.waitForTimeout(900);
        check('phone: form opens for the new station', `${await folded()} ${(await page.inputValue('#searchInput')).slice(0, 4)}`, 'false Graz');
    })(),
]);
await browser.close();
