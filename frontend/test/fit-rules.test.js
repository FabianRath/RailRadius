import { test } from 'node:test';
import assert from 'node:assert/strict';
import { fitPadding } from '../js/fit-rules.js';

test('on a large map the margin is the same on every side, beside a panel too', () => {
    assert.deepEqual(fitPadding({ width: 1440, height: 800 }), { top: 50, left: 50, right: 50, bottom: 50 });
    assert.deepEqual(fitPadding({ width: 1440, height: 800 }, { right: 380 }),
        { top: 50, left: 50, right: 430, bottom: 50 });
});

test('above a phone\'s bottom sheet most of the free strip stays for the journey', () => {
    // The page at 360 × 640 px: 50 px margins would leave 1 px of the 101 px strip and show the whole world
    const { top, bottom } = fitPadding({ width: 360, height: 337 }, { bottom: 236 });

    assert.deepEqual([top, bottom], [15, 251]);
});
