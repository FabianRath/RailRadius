import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createLayout, degreesOf, isSettled, pinNode, releaseNode, stepLayout } from '../js/network-layout.js';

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

test('a pinned station stays where it is dragged, a released one moves freely', () => {
    const layout = createLayout(3, new Int32Array([0, 1, 1, 2]), 1);

    pinNode(layout, 1, 500, -500);
    for (let tick = 0; tick < 50; tick++) stepLayout(layout);

    assert.deepEqual([layout.x[1], layout.y[1]], [500, -500]);
    assert.ok(!isSettled(layout));
    releaseNode(layout);
    settle(layout);
    assert.notDeepEqual([layout.x[1], layout.y[1]], [500, -500]);
});
