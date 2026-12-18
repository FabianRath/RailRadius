import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createLayout, degreesOf, isSettled, layoutProgress, stepLayout } from '../js/network-layout.js';

function distance(layout, a, b) {
    return Math.hypot(layout.x[a] - layout.x[b], layout.y[a] - layout.y[b]);
}

function settle(layout) {
    for (let tick = 0; !isSettled(layout); tick++) {
        assert.ok(tick < 1000, 'layout never settles');
        stepLayout(layout);
    }
}

test('degrees count each link at both ends', () => {
    assert.deepEqual([...degreesOf(3, new Int32Array([0, 1, 1, 2]))], [1, 2, 1]);
});

test('linked stations end up closer than unlinked ones', () => {
    // Two lines of four stations each, not linked to each other.
    const layout = createLayout(8, new Int32Array([0, 1, 1, 2, 2, 3, 4, 5, 5, 6, 6, 7]), 1);

    settle(layout);

    assert.ok(layout.x.every(Number.isFinite) && layout.y.every(Number.isFinite));
    assert.ok(distance(layout, 0, 1) < distance(layout, 0, 2));
    assert.ok(distance(layout, 0, 1) < distance(layout, 1, 5));
});

test('stations on top of each other are pushed apart', () => {
    const layout = createLayout(3, new Int32Array(0), 1);
    layout.x.fill(5);
    layout.y.fill(5);

    settle(layout);

    assert.ok(distance(layout, 0, 1) > 1 && distance(layout, 1, 2) > 1);
});

test('separate parts stay apart while the layout runs', () => {
    // A star of nine stations and a line of three, not linked to each other
    const star = Array.from({ length: 8 }, (_, leaf) => [0, leaf + 1]);
    const layout = createLayout(12, Int32Array.from([...star, [9, 10], [10, 11]].flat()), 1);

    settle(layout);

    const box = nodes => ({
        minX: Math.min(...nodes.map(node => layout.x[node])), maxX: Math.max(...nodes.map(node => layout.x[node])),
        minY: Math.min(...nodes.map(node => layout.y[node])), maxY: Math.max(...nodes.map(node => layout.y[node])),
    });
    const starBox = box([...Array(9).keys()]);
    const lineBox = box([9, 10, 11]);
    const gapX = Math.max(lineBox.minX - starBox.maxX, starBox.minX - lineBox.maxX);
    const gapY = Math.max(lineBox.minY - starBox.maxY, starBox.minY - lineBox.maxY);
    assert.ok(Math.max(gapX, gapY) >= 6 * 30 - 1e-9);
});

test('progress runs from 0 at the start to 1 once settled, half way after half the steps', () => {
    const layout = createLayout(2, Int32Array.from([0, 1]), 1);

    assert.equal(layoutProgress(layout), 0);
    for (let tick = 0; tick < 150; tick++) stepLayout(layout);
    assert.ok(Math.abs(layoutProgress(layout) - 0.5) < 0.01);
    settle(layout);
    assert.equal(layoutProgress(layout), 1);
});
