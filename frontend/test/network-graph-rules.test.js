import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
    anchoredView, fittedView, boundsOf, feedColours, findStations, fitView, labelledNodes, linksByColour, nearestNode,
    neighbourhood, subgraphEdges, uncrowdedLabels, zoomAt,
} from '../js/network-graph-rules.js';
import { legendHtml, stationDescriptionHtml, stationItemHtml } from '../js/network-graph-html.js';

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
    const view = zoomAt({ scale: 1, offsetX: 10, offsetY: 20, turned: true }, 110, 220, 2, 0.5, 4);

    assert.equal(view.scale, 2);
    assert.equal(view.turned, true);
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

test('a neighbourhood takes every station up to the distance, and says when none lie further out', () => {
    assert.deepEqual(neighbourhood(STAR_LINE, 0, 2), { nodes: [0, 1, 2, 5, 6, 7], depth: 2 });
    assert.deepEqual(neighbourhood(STAR_LINE, 0, 1000), { nodes: [0, 1, 2, 5, 6, 7, 3, 4], depth: 4 });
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

test('the feeds with the most stations get their own colours, the others share one', () => {
    const { colours, legend } = feedColours(['a:1', 'b:1', 'a:2', 'c:1', 'b:2', 'a:3', 'd:1'], 2);

    assert.deepEqual([...colours], [0, 1, 0, 2, 1, 0, 2]);
    assert.deepEqual(legend, [
        { source: 'a', count: 3, colour: 0 },
        { source: 'b', count: 2, colour: 1 },
        { source: null, count: 2, colour: 2, others: [{ source: 'c', count: 1 }, { source: 'd', count: 1 }] },
    ]);
    assert.deepEqual(feedColours(['a:1'], 2).legend, [{ source: 'a', count: 1, colour: 0 }]);
});

test('a tall layout is turned a quarter to fill a wide canvas, a nearly square one is not', () => {
    const tall = fitView({ minX: 0, maxX: 100, minY: 0, maxY: 400 }, 800, 400, 0);
    const square = fitView({ minX: 0, maxX: 100, minY: 0, maxY: 105 }, 800, 400, 0);

    assert.equal(tall.turned, true);
    assert.equal(tall.scale, 2);
    assert.equal(200 * tall.scale + tall.offsetX, 400);
    assert.equal(square.turned, false);
});

test('a label that overlaps one before it is left out', () => {
    const box = (left, top) => ({ left, top, right: left + 50, bottom: top + 10 });

    assert.deepEqual(uncrowdedLabels([box(0, 0), box(40, 5), box(60, 0), box(0, 10)]), [0, 2, 3]);
});

test('fitting a few stations close together stops zooming in, with them in the middle', () => {
    const view = fittedView(Float32Array.from([0, 0, 2, 2]), { width: 400, height: 300 });

    assert.deepEqual(view, { scale: 4, turned: false, offsetX: 196, offsetY: 146 });
});

test('a clicked station stays under the pointer, at the same zoom or closer in, never further out', () => {
    const fitted = { scale: 0.5, turned: false, offsetX: 0, offsetY: 0 };
    const kept = anchoredView(fitted, 2, { x: 10, y: -5 }, { x: 300, y: 200 });

    assert.deepEqual(kept, { scale: 2, turned: false, offsetX: 280, offsetY: 210 });
    assert.deepEqual(anchoredView(fitted, 0.1, { x: 10, y: -5 }, { x: 300, y: 200 }),
        { scale: 0.5, turned: false, offsetX: 295, offsetY: 202.5 });
    const turned = anchoredView({ ...fitted, turned: true }, 2, { x: 10, y: -5 }, { x: 300, y: 200 });
    assert.equal(-5 * turned.scale + turned.offsetX, 300);
    assert.equal(10 * turned.scale + turned.offsetY, 200);
});

test('links are grouped by the colour of their feed, those between two feeds apart, in their order', () => {
    const edges = Int32Array.from([0, 1, 1, 2, 2, 3, 3, 4, 1, 0]);
    const groups = linksByColour(edges, Uint8Array.from([0, 0, 1, 1, 2]), 2);

    assert.deepEqual(groups.map(pairs => [...pairs]), [[1, 2, 3, 4], [0, 1, 1, 0], [2, 3], []]);
});

test('names and IDs from the timetables are written as text, never as markup', () => {
    const station = { name: '<img src=x>', id: '<b>:"quoted"', country: 'AT' };
    const others = [{ source: '<img>', count: 1 }];
    const legend = [{ source: '<b>', count: 1, colour: 0 }, { source: null, count: 1, colour: 1, others }];
    const written = stationItemHtml(0, station, 2) + stationDescriptionHtml(station, 1, false)
        + legendHtml(legend, true);

    assert.doesNotMatch(written, /<img|<b>|"quoted"/);
});
