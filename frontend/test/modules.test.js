import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

// Node's tests import only the DOM-free modules, and the page loads the admin modules and workers late, so an export
// moved or renamed there would otherwise show only in the browser
test('every module finds the files and exports it imports', () => {
    const script = fileURLToPath(new URL('link-modules.mjs', import.meta.url));
    const output = execFileSync(process.execPath, ['--experimental-vm-modules', '--no-warnings', script],
        { encoding: 'utf8' });

    const { modules, lazyNames } = JSON.parse(output);
    assert.ok(modules > 50 && lazyNames > 0, output);
});
