import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

test('vendored assets use the versioned immutable path', async () => {
    const index = await readFile(new URL('../index.html', import.meta.url), 'utf8');
    const map = await readFile(new URL('../js/map.js', import.meta.url), 'utf8');
    const tokens = await readFile(new URL('../css/tokens.css', import.meta.url), 'utf8');

    assert.match(index, /vendor\/v1\/maplibre-gl\/maplibre-gl\.css/);
    assert.match(map, /vendor\/v1\/maplibre-gl\/maplibre-gl\.mjs/);
    assert.doesNotMatch(index, /["']vendor\/maplibre-gl\//);
    assert.match(tokens, /vendor\/v1\/fonts\//);
    assert.doesNotMatch(tokens, /["']\.\.\/vendor\/fonts\//);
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
