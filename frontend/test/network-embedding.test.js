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

test('separate parts of the network start without overlapping', () => {
    const ring = Array.from({ length: 12 }, (_, node) => [node, (node + 1) % 12]);
    const positions = positionsOf(16, [...ring, [12, 13], [13, 14], [14, 15]]);
    const box = nodes => ({
        minX: Math.min(...nodes.map(node => positions.x[node])),
        maxX: Math.max(...nodes.map(node => positions.x[node])),
        minY: Math.min(...nodes.map(node => positions.y[node])),
        maxY: Math.max(...nodes.map(node => positions.y[node])),
    });
    const ringBox = box([...Array(12).keys()]);
    const lineBox = box([12, 13, 14, 15]);

    assert.ok(ringBox.maxX < lineBox.minX || lineBox.maxX < ringBox.minX
        || ringBox.maxY < lineBox.minY || lineBox.maxY < ringBox.minY);
    assert.ok([...positions.x, ...positions.y].every(Number.isFinite));
});
