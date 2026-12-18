import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
    boundsOf, findStations, fitView, labelledNodes, nearestNode, neighbourhood, subgraphEdges, zoomAt,
} from '../js/network-graph-rules.js';

test('fitted view puts the layout inside the padded canvas', () => {
    const positions = new Float32Array([-100, 20, 300, -50, 40, 80]);
    const view = fitView(boundsOf(positions), 800, 500, 20);

    for (let index = 0; index < positions.length; index += 2) {
        const x = positions[index] * view.scale + view.offsetX;
        const y = positions[index + 1] * view.scale + view.offsetY;
        assert.ok(x >= 20 - 1e-9 && x <= 780 + 1e-9 && y >= 20 - 1e-9 && y <= 480 + 1e-9);
    }
    assert.equal(boundsOf(new Float32Array(0)), null);
});

test('zooming keeps the point under the pointer and stays within the scale limits', () => {
    const view = zoomAt({ scale: 1, offsetX: 10, offsetY: 20 }, 110, 220, 2, 0.5, 4);

    assert.equal(view.scale, 2);
    assert.equal((110 - view.offsetX) / view.scale, 100);
    assert.equal((220 - view.offsetY) / view.scale, 200);
    assert.equal(zoomAt(view, 0, 0, 10, 0.5, 4).scale, 4);
});

test('the nearest node counts only within the hit distance', () => {
    const positions = new Float32Array([0, 0, 10, 0]);

    assert.equal(nearestNode(positions, 7, 1, 5), 1);
    assert.equal(nearestNode(positions, 5, 30, 5), -1);
});

test('labels go to the best-linked nodes first', () => {
    assert.deepEqual(labelledNodes([0, 1, 2, 3], new Uint32Array([1, 4, 2, 3]), 2), [1, 3]);
    assert.deepEqual(labelledNodes([0, 1], new Uint32Array([1, 4]), 5), [0, 1]);
});

// 0 - 1 - 2 - 3 - 4 and 1 - 5, 1 - 6, 1 - 7
const STAR_LINE = { offsets: Uint32Array.from([0, 1, 6, 8, 10, 11, 12, 13, 14]),
    neighbours: Uint32Array.from([1, 0, 2, 5, 6, 7, 1, 3, 2, 4, 3, 1, 1, 1]) };

test('a neighbourhood takes whole rings of stations up to the distance', () => {
    assert.deepEqual(neighbourhood(STAR_LINE, 0, 2, 100), { nodes: [0, 1, 2, 5, 6, 7], depth: 2 });
    assert.deepEqual(neighbourhood(STAR_LINE, 0, 10, 100).depth, 4);
});

test('a neighbourhood stops before a ring that would pass the station limit, but keeps the first', () => {
    assert.deepEqual(neighbourhood(STAR_LINE, 0, 3, 5), { nodes: [0, 1], depth: 1 });
    assert.deepEqual(neighbourhood(STAR_LINE, 1, 3, 2), { nodes: [1, 0, 2, 5, 6, 7], depth: 1 });
});

test('subgraph links are the links among its nodes, renumbered', () => {
    assert.deepEqual([...subgraphEdges(Int32Array.from([0, 1, 1, 2, 2, 3]), 4, [2, 1])], [1, 0]);
});

test('station search ranks exact names, then names starting with the query, then by links', () => {
    const folded = ['wien meidling', 'wien', 'neu wien', 'wiener neustadt', 'graz'];
    const degrees = Uint32Array.from([9, 1, 20, 5, 30]);

    assert.deepEqual(findStations(folded, degrees, 'Wíen', 10), [1, 0, 3, 2]);
    assert.deepEqual(findStations(folded, degrees, '  ', 10), []);
});
