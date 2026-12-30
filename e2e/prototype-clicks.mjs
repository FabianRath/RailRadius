// PROTOTYPE: node prototype-clicks.mjs clicks | timing: switches pages by real clicks in every variant; times the views
import { chromium } from '@playwright/test';
const [what, folder = '.'] = process.argv.slice(2);
const browser = await chromium.launch({ args: ['--use-angle=d3d11', '--ignore-gpu-blocklist'] });
const BASE = 'http://localhost:8085/?variant=';
const shown = page => page.evaluate(() => [document.body.dataset.page, new URLSearchParams(location.search).get('page') ?? 'search',
    [...document.querySelectorAll('.pp-view')].filter(v => getComputedStyle(v).visibility === 'visible').map(v => v.dataset.viewOf).join() || 'search',
    document.querySelector('[data-goto][aria-current]')?.dataset.goto].join('/'));
async function clicks(variant, phone) {
    const errors = [];
    const page = await browser.newPage({ viewport: phone ? { width: 384, height: 660 } : { width: 1440, height: 810 }, hasTouch: phone, locale: phone ? 'de-DE' : 'en-GB' });
    page.on('pageerror', error => errors.push(error.message));
    page.on('console', message => { if (message.type() === 'error') errors.push(message.text()); });
    await page.goto(`${BASE}${variant}&from=austria:Pat:49:1349&transfers=1`);
    await page.waitForFunction(() => !document.getElementById('resultsSection').disabled, null, { timeout: 30000 });
    await page.waitForTimeout(phone ? 1500 : 4000);
    const steps = [];
    const expect = async name => { const got = await shown(page); steps.push(got === [name, name, name, name].join('/') ? name : `WRONG ${name}: ${got}`); };
    for (const name of ['landscape', 'graph', 'search', 'graph', 'landscape', 'search']) {
        if (variant === 'B') await page.click('.pp-title');
        await page.click(`[data-goto="${name}"]`);
        await page.waitForFunction(n => document.body.dataset.page === n, name, { timeout: 15000 });
        await page.waitForTimeout(1700);
        await expect(name);
        if (steps.length < 3) await page.screenshot({ path: `${folder}/click-${phone ? 'phone' : 'desktop'}-${variant}-${name}.png` });
    }
    await page.goBack();
    await page.waitForTimeout(2500);
    await expect('landscape');
    const share = phone ? await page.evaluate(() => {
        const main = document.querySelector('.board-main').getBoundingClientRect();
        const band = document.querySelector('.pp-band').offsetHeight;
        return Math.round(100 * main.height / (innerHeight - band));
    }) : null;
    console.log(variant, phone ? 'phone' : 'desktop', steps.join(' > '), phone ? `| landscape has ${share} % of the screen` : '', errors.length ? 'ERRORS ' + [...new Set(errors)].join(' | ') : 'no errors');
    await page.close();
}
async function timing() {
    const page = await browser.newPage({ viewport: { width: 1440, height: 810 } });
    const mark = name => page.waitForFunction(n => performance.getEntriesByName(n)[0]?.startTime, name, { timeout: 40000 }).then(h => h.jsonValue());
    for (const run of ['first visit', 'reload']) {
        if (run === 'reload') await page.reload(); else await page.goto(BASE + 'A&page=landscape');
        console.log(run, 'landscape page: 3D view drawn after', Math.round(await mark('landscape-drawn')), 'ms');
    }
    await page.goto(BASE + 'A&page=graph');
    console.log('graph page: drawn after', Math.round(await mark('graph-drawn')), 'ms');
    await page.goto(BASE + 'A');
    await page.waitForFunction(() => performance.getEntriesByName('landscape-drawn').length, null, { timeout: 40000 });
    const click = await page.evaluate(async () => { const t = performance.now(); document.querySelector('[data-goto="landscape"]').click(); await new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r))); return performance.now() - t; });
    console.log('switch search > landscape once warm:', Math.round(click), 'ms');
    // Today: the admin panel on the same data and server
    await page.goto(BASE + 'A&band=0');
    await page.click('#devToggle'); await page.fill('#devToken', 'dev'); await page.press('#devToken', 'Enter');
    await page.click('#adminOpen');
    await page.click('[data-tab="network"]');
    let t = Date.now();
    await page.waitForFunction(() => /links$/.test(document.getElementById('networkGraphStatus').textContent), null, { timeout: 60000 });
    console.log('admin panel today, graph:', Date.now() - t, 'ms');
    t = Date.now();
    await page.click('[data-network-view="landscape"]');
    await page.waitForFunction(() => /stretches/.test(document.getElementById('landscapeStatus').textContent), null, { timeout: 60000 });
    console.log('admin panel today, terrain built after', Date.now() - t, 'ms (server had it counted already)');
}
if (what === 'timing') await timing();
else await Promise.all([...folder === '.' ? 'ABCDE' : (process.argv[4] ?? 'ABCDE')].map(v => clicks(v, process.argv[5] === 'phone')));
await browser.close();
