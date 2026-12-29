import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { glob, readFile } from 'node:fs/promises';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

import { icon } from '../js/icons.js';

test('every icon the page names is one of the copied ones', async () => {
    const root = new URL('../', import.meta.url);
    const paths = ['index.html', ...await Array.fromAsync(glob('js/**/*.js', { cwd: root }))];
    const sources = (await Promise.all(paths.map(path => readFile(new URL(path.replaceAll('\\', '/'), root), 'utf8'))))
        .join('\n');
    // A name stands first in the call or attribute, or is one of the two a condition picks from
    const named = [
        ...[...sources.matchAll(/(?:\b(?:icon|noteHtml)\(|data-icon=)['"]([\w-]+)['"]/g)].map(match => match[1]),
        ...[...sources.matchAll(/\bicon\([^()]*\? '([\w-]+)' : '([\w-]+)'\)/g)].flatMap(match => match.slice(1)),
    ];

    assert.ok(named.length > 10);
    assert.deepEqual(named.filter(name => icon(name).includes('undefined')), []);
});

// Node's tests import only the DOM-free modules, and the page loads the admin modules and workers late, so an export
// moved or renamed there would otherwise show only in the browser
test('every module finds the files and exports it imports', () => {
    const script = fileURLToPath(new URL('link-modules.mjs', import.meta.url));
    const output = execFileSync(process.execPath, ['--experimental-vm-modules', '--no-warnings', script],
        { encoding: 'utf8' });

    const { modules, lazyNames } = JSON.parse(output);
    assert.ok(modules > 50 && lazyNames > 0, output);
});
