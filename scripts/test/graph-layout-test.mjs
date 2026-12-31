// Checks scripts/graph-layout.mjs (#488) without a server: its layout places each station once, the same every run and
// the parts apart, and the lines it writes are the recorded ones that the server's NetworkLayoutsTest reads.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';
import { encodeLayout } from '../graph-layout.mjs';
import { layOutNetwork } from '../lib/network-layout.mjs';

const root = new URL('../../', import.meta.url);

// A ring of six stations and, numbered between them, a line of three of its own
const LINKS = Int32Array.from([0, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 0, 1, 7, 7, 8]);
const RING = [0, 2, 3, 4, 5, 6];
const LINE = [1, 7, 8];

test('lays each part out and sets the parts side by side, the same every run', () => {
    const { x, y } = layOutNetwork(9, LINKS);

    assert.deepEqual(layOutNetwork(9, LINKS), { x, y });
    assert.ok(x.every(Number.isFinite) && y.every(Number.isFinite));
    const link = Math.hypot(x[2] - x[0], y[2] - y[0]);
    assert.ok(link > 10 && link < 90, `a link of ${link}`);
    const apart = Math.min(...RING.flatMap(a => LINE.map(b => Math.hypot(x[a] - x[b], y[a] - y[b]))));
    assert.ok(apart >= 180 - 1e-9, `parts ${apart} apart`);
});

test('writes the lines of the recorded sample', async () => {
    const sample = await readFile(new URL('backend/src/test/resources/graph-layout-sample.tsv', root), 'utf8');
    const stations = [['kappa:K1', 'Kappa Central', 'KA'], ['kappa:K2', 'Kappa East', 'KA']];

    assert.equal(encodeLayout(stations, [-30.2, 0.4], [0, -0.4]), sample);
});
