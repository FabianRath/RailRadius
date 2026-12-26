import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

const VENDOR_CACHE = '../../backend/src/main/java/com/railradius/config/WebConfig.java';

/** The folder the server lets browsers keep for a year. */
async function vendorPath() {
    const config = await readFile(new URL(VENDOR_CACHE, import.meta.url), 'utf8');
    return config.match(/VENDOR_PATH = "([^"]+)"/)[1];
}

test('vendored assets use the versioned immutable path', async () => {
    const path = await vendorPath();
    for (const file of ['index.html', 'js/map.js', 'css/tokens.css']) {
        const text = await readFile(new URL(`../${file}`, import.meta.url), 'utf8');
        const used = text.match(/vendor\/[^'")\s]+/g);

        assert.ok(used.length > 0 && used.every(asset => asset.startsWith(path)), `${file} uses ${used}`);
    }
});

// Browsers that were on the site before it kept v1 without the embedder policy: a page with it refuses the map's worker
test('no browser has kept the vendored assets without the headers the page needs', async () => {
    assert.notEqual(await vendorPath(), 'vendor/v1/');
});

test('admin panel stays out of the eager main module graph', async () => {
    const main = await readFile(new URL('../js/main.js', import.meta.url), 'utf8');

    assert.doesNotMatch(main, /from ['"]\.\/admin-panel\.js['"]/);
    assert.match(main, /import\(['"]\.\/admin-panel\.js['"]\)/);
});

test('index preloads only the direct first-load module wave', async () => {
    const index = await readFile(new URL('../index.html', import.meta.url), 'utf8');
    const hints = [...index.matchAll(/<link rel="modulepreload" href="([^"]+)">/g)]
        .map(match => match[1]);

    assert.ok(hints.includes('js/main.js'));
    assert.ok(hints.includes('js/map.js'));
    assert.ok(hints.includes('js/api.js'));
    assert.ok(!hints.includes('js/admin-panel.js'));
    assert.ok(hints.length < 30);
});
