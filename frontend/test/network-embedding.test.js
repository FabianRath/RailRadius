import { test } from 'node:test';
import assert from 'node:assert/strict';
import { adjacencyOf, degreesOf, startPositions } from '../js/network-embedding.js';

function positionsOf(nodeCount, links) {
    const edges = Int32Array.from(links.flat());
    return startPositions(adjacencyOf(degreesOf(nodeCount, edges), edges), nodeCount, 30);
}

function distance({ x, y }, a, b) {
    return Math.hypot(x[a] - x[b], y[a] - y[b]);
}

test('degrees count each link at both ends', () => {
    assert.deepEqual([...degreesOf(3, new Int32Array([0, 1, 1, 2]))], [1, 2, 1]);
});

test('adjacency lists every link at both of its nodes', () => {
    const { offsets, neighbours } = adjacencyOf(new Uint32Array([2, 1, 1]), new Int32Array([0, 1, 2, 0]));
    const of = node => [...neighbours.slice(offsets[node], offsets[node + 1])].sort();

    assert.deepEqual(of(0), [1, 2]);
    assert.deepEqual(of(1), [0]);
    assert.deepEqual(of(2), [0]);
});

test('a line of stations starts in order along a line', () => {
    const line = Array.from({ length: 9 }, (_, node) => [node, node + 1]);
    const positions = positionsOf(10, line);

    for (let node = 1; node < 9; node++) {
        assert.ok(distance(positions, 0, node) < distance(positions, 0, node + 1));
    }
    const links = line.map(([from, to]) => distance(positions, from, to)).sort((a, b) => a - b);
    assert.ok(Math.abs(links[links.length >> 1] - 30) < 1e-9);
});
