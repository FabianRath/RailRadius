// PROTOTYPE: node prototype-shots.mjs thumbs | <folder> [variants] [desktop|phone|tablet]: pictures of the pages
import { chromium } from '@playwright/test';
const [target, variants = 'ABCDE', device = 'desktop'] = process.argv.slice(2);
const SIZES = { desktop: { width: 1440, height: 810 }, tablet: { width: 1000, height: 760 }, phone: { width: 384, height: 660 } };
const URL_ = 'http://localhost:8085/';
const SEARCH = 'from=austria:Pat:49:1349&transfers=1';
const browser = await chromium.launch({ args: ['--use-angle=d3d11', '--ignore-gpu-blocklist'] });
const problems = [];
async function open(size, query, bypassCSP = false) {
    const page = await browser.newPage({ viewport: size, locale: 'en-GB', hasTouch: size.width < 768, bypassCSP });
    page.on('pageerror', error => problems.push(`${query}: ${error.message}`));
    page.on('console', message => { if (message.type() === 'error') problems.push(`${query}: ${message.text()}`); });
    await page.goto(URL_ + '?' + query);
    return page;
}
async function settled(page, name) {
    if (name === 'landscape') await page.waitForSelector('.pp-map.is-drawn', { timeout: 40000 });
    if (name === 'graph') await page.waitForFunction(() => performance.getEntriesByName('graph-drawn').length > 0);
    if (name === 'search') await page.waitForFunction(() => /\d/.test(document.getElementById('reachableCount').textContent)
        && !document.querySelector('.btn-loading'), null, { timeout: 30000 });
    await page.waitForTimeout(name === 'search' ? 3000 : 900);
}
if (target === 'thumbs') {
    await Promise.all(['search', 'landscape', 'graph'].map(async name => {
        const page = await open({ width: 1280, height: 844 }, `variant=A&band=0${name === 'search' ? '&' + SEARCH : `&page=${name}`}`, true);
        await settled(page, name);
        await page.addStyleTag({ content: '.pp-scale,.pp-legend,.maplibregl-control-container,.map-notices,.map-corner,.pp-tools{display:none!important}' });
        await page.locator('.board-main').screenshot({ path: `../frontend/prototype/thumbs/${name}.jpg`, type: 'jpeg', quality: 72 });
    }));
} else {
    await Promise.all([...variants].map(async variant => {
        for (const name of ['search', 'landscape', 'graph']) {
            const page = await open(SIZES[device], `variant=${variant}${name === 'landscape' ? '&page=landscape' : name === 'graph' ? '&page=graph' : '&' + SEARCH}`);
            await settled(page, name);
            await page.screenshot({ path: `${target}/${device}-${variant}-${name}.png` });
            await page.close();
        }
    }));
}
console.log(problems.length ? problems.join('\n') : 'no page errors');
await browser.close();
