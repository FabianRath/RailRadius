import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { posix } from 'node:path';
import test from 'node:test';

const VENDOR_CACHE = '../../backend/src/main/java/com/railradius/config/WebConfig.java';

/** The folder the server lets browsers keep for a year. */
async function vendorPath() {
    const config = await readFile(new URL(VENDOR_CACHE, import.meta.url), 'utf8');
    return config.match(/VENDOR_PATH = "([^"]+)"/)[1];
}

test('vendored assets use the versioned immutable path', async () => {
    const path = await vendorPath();
    for (const file of ['index.html', 'js/map-loading.js', 'js/glyph-worker.js', 'css/tokens.css']) {
        const text = await readFile(new URL(`../${file}`, import.meta.url), 'utf8');
        const used = text.match(/vendor\/[^'")\s]+/g);

        assert.ok(used.length > 0 && used.every(asset => asset.startsWith(path)), `${file} uses ${used}`);
    }
});

// Browsers that were on the site before it kept v1 without the embedder policy: a page with it refuses the map's worker
test('no browser has kept the vendored assets without the headers the page needs', async () => {
    assert.notEqual(await vendorPath(), 'vendor/v1/');
});

// Two thirds of the page's bytes: the form works before them (#420)
test('MapLibre stays out of the eager main module graph', async () => {
    assert.deepEqual([...await moduleGraph()].filter(module => module.startsWith('vendor/')), []);
});

test('admin panel stays out of the eager main module graph', async () => {
    const main = await readFile(new URL('../js/main.js', import.meta.url), 'utf8');

    assert.doesNotMatch(main, /from ['"]\.\/admin-panel\.js['"]/);
    assert.match(main, /import\(['"]\.\/admin-panel\.js['"]\)/);
});

/** The files main.js imports, directly or through others: what a page needs before it can start. */
async function moduleGraph() {
    const graph = new Set(['js/main.js']);
    // A Set's loop also visits what is added while it runs
    for (const module of graph) {
        const text = await readFile(new URL(`../${module}`, import.meta.url), 'utf8');
        for (const [, path] of text.matchAll(/^(?:import|export)\s(?:[^;]*?\sfrom\s+)?'(\.[^']+)'/gm)) {
            graph.add(posix.join(posix.dirname(module), path));
        }
    }
    return graph;
}

test('index preloads exactly the modules main.js needs, so none is found only after another has loaded', async () => {
    const index = await readFile(new URL('../index.html', import.meta.url), 'utf8');
    const hints = [...index.matchAll(/<link rel="modulepreload" href="([^"]+)">/g)]
        .map(match => match[1]);

    assert.deepEqual(hints.toSorted(), [...await moduleGraph()].toSorted());
});
