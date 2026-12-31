import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';

import { addressWithQuery, homeOf, mayLoadAhead, PAGES, pageOf, queryOf, slideDirection } from '../js/pages.js';

const WEB_CONFIG = '../../backend/src/main/java/com/railradius/config/WebConfig.java';

test('an address names its page, and any other the search', () => {
    assert.equal(pageOf('/'), 'search');
    assert.equal(pageOf('/index.html'), 'search');
    assert.equal(pageOf('/graph'), 'graph');
    assert.equal(pageOf('/landscape'), 'landscape');
    assert.equal(pageOf('/graph/'), 'search');
    assert.equal(pageOf('/anything'), 'search');
});

test('the server answers every page address beside the welcome page with index.html', () => {
    const config = readFileSync(new URL(WEB_CONFIG, import.meta.url), 'utf8');
    const served = [...config.match(/PAGE_PATHS = List\.of\(([^)]*)\)/)[1].matchAll(/"([^"]+)"/g)]
        .map(match => match[1]);

    assert.deepEqual(served, PAGES.filter(page => page.name !== 'search').flatMap(page => page.paths));
});

test('every page has a tab, in the order of the pages, and a box with a bar and a view', () => {
    const index = readFileSync(new URL('../index.html', import.meta.url), 'utf8');

    const tabs = [...index.matchAll(/<a class="site-tab" href="([^"]+)" data-goto="([^"]+)"/g)];
    assert.deepEqual(tabs.map(([, href, name]) => [href, name]), PAGES.map(({ name }) => [homeOf(name), name]));
    for (const { name } of PAGES) {
        assert.match(index, new RegExp(`<div class="page" data-page="${name}"( inert)?>\\s+<header [^>]*>`));
    }
});

test('the pages slide the way their tabs lie', () => {
    assert.equal(slideDirection('search', 'graph'), 'left');
    assert.equal(slideDirection('graph', 'search'), 'right');
});

test('a new query keeps the page\'s path and hash', () => {
    assert.equal(addressWithQuery('/', 'from=a:1'), '/?from=a:1');
    assert.equal(addressWithQuery('/index.html?from=a:1&x=2#top', 'from=b:2'), '/index.html?from=b:2#top');
    assert.equal(addressWithQuery('/graph#a?b', 'from=c:3'), '/graph?from=c:3#a?b');
});

test('the query of an address leaves the hash out', () => {
    assert.equal(queryOf('/graph?from=a:1#top'), '?from=a:1');
    assert.equal(queryOf('/graph#a?b'), '');
});

test('the other pages are loaded ahead on a computer without data saving only', () => {
    assert.equal(mayLoadAhead({ phone: false, saveData: false }), true);
    assert.equal(mayLoadAhead({ phone: true, saveData: false }), false);
    assert.equal(mayLoadAhead({ phone: false, saveData: true }), false);
});

test('the sitemap lists every page', () => {
    const sitemap = readFileSync(new URL('../sitemap.xml', import.meta.url), 'utf8');

    for (const { name } of PAGES) assert.ok(sitemap.includes(`<loc>https://railradius.de${homeOf(name)}</loc>`), name);
});
