import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';

import { PAGES, pageOf } from '../js/pages.js';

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

test('every page has a bar and a view in the markup', () => {
    const index = readFileSync(new URL('../index.html', import.meta.url), 'utf8');

    for (const { name } of PAGES) {
        assert.match(index, new RegExp(`<header [^>]*data-page="${name}"`));
        assert.match(index, new RegExp(`<main [^>]*data-page="${name}"`));
    }
});
