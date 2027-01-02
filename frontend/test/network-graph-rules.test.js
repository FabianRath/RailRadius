import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
    ledView, needsPicture, pictureMargin, pictureRatio, boundsOf, feedColours, findStations, labelCandidates,
    fitView, labelledNodes, linksByColour, movedPicture, nearestNode, neighbourhood, subgraphEdges, uncrowdedLabels,
    zoomAt,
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
    const view = fitView({ minX: 0, maxX: 2, minY: 0, maxY: 2 }, 400, 300, 40);

    assert.deepEqual(view, { scale: 4, turned: false, offsetX: 196, offsetY: 146 });
});

test('links are grouped by their colour, those between two colours apart, in their order', () => {
    const edges = Int32Array.from([0, 1, 1, 2, 2, 3, 3, 4, 1, 0]);
    const groups = linksByColour(edges, Uint8Array.from([0, 0, 1, 1, 2]), 2);

    assert.deepEqual(groups.map(pairs => [...pairs]), [[1, 2, 3, 4], [0, 1, 1, 0], [2, 3], []]);
});

test('a part without a centre names its best-linked stations in view, and nothing else', () => {
    const degrees = [1, 5, 3, 2];

    assert.deepEqual(labelCandidates([0, 2, 3], degrees, null, -1, 2), [2, 3]);
});

test('the centre is named first also beyond the limit, and the hovered station instead of it', () => {
    const degrees = [1, 5, 3, 2];

    assert.deepEqual(labelCandidates([1, 2, 3], degrees, null, 0, 2), [0, 1, 2]);
    assert.deepEqual(labelCandidates([1, 2, 3], degrees, { node: 3, nodes: new Set([3, 1]) }, -1, 2), [3, 1]);
});

test('a picture of the canvas follows the view it was taken at to a panned and zoomed one', () => {
    const from = { scale: 1, offsetX: 10, offsetY: 20 };
    const to = zoomAt({ ...from, offsetX: 40 }, 0, 0, 2, 0.1, 10);

    const picture = movedPicture(from, to, { width: 100, height: 50 });

    // The layout's origin lay at (10, 20) on the picture and lies at (80, 40) now
    assert.deepEqual(picture, { x: 60, y: 0, width: 200, height: 100 });
});

test('a layout that may not turn stays upright where turning would show it larger', () => {
    const bounds = boundsOf(new Float32Array([0, 0, 400, 100]));

    assert.equal(fitView(bounds, 200, 500, 0).turned, true);
    const upright = fitView(bounds, 200, 500, 0, false);

    assert.deepEqual([upright.turned, upright.scale], [false, 0.5]);
});

test('with a clearance a label also gives way to one it only comes close to', () => {
    const boxes = [{ left: 0, top: 0, right: 10, bottom: 10 }, { left: 30, top: 0, right: 40, bottom: 10 }];

    assert.deepEqual(uncrowdedLabels(boxes), [0, 1]);
    assert.deepEqual(uncrowdedLabels(boxes, 30), [0]);
    assert.deepEqual(uncrowdedLabels(boxes, 20), [0, 1]);
});

test('the picture\'s margin is half the shorter side, in whole device pixels, and its pixels are capped', () => {
    assert.equal(pictureMargin({ width: 384, height: 443 }, 2.625), 192);
    assert.equal(pictureMargin({ width: 383, height: 443 }, 2) * 2, 383);
    assert.equal(pictureRatio(768, 827, 2.625), 2.625);
    assert.ok(Math.abs(3000 * 2000 * pictureRatio(3000, 2000, 2) ** 2 - 6e6) < 1);
});

test('a held view keeps its picture through small moves and zooms, a resting one wants it exact', () => {
    const view = { scale: 1, offsetX: 0, offsetY: 0 };
    const asked = { view, hovered: -1, width: 400, height: 500 };
    const at = change => ({ ...asked, view: { ...view, ...change } });

    assert.equal(needsPicture(null, asked, 200, true), true);
    assert.equal(needsPicture(asked, at({ offsetX: 40, scale: 1.1 }), 200, true), false);
    assert.equal(needsPicture(asked, at({ offsetY: -60 }), 200, true), true);
    assert.equal(needsPicture(asked, at({ scale: 1.3 }), 200, true), true);
    assert.equal(needsPicture(asked, at({ scale: 0.8 }), 200, true), true);
    assert.equal(needsPicture(asked, asked, 200, false), false);
    assert.equal(needsPicture({ ...asked, led: true }, asked, 200, false), true);
    assert.equal(needsPicture(asked, at({ offsetX: 1 }), 200, false), true);
    assert.equal(needsPicture(asked, { ...asked, hovered: 3 }, 200, true), true);
    assert.equal(needsPicture(asked, { ...asked, width: 401 }, 200, true), true);
});

test('a pan\'s picture is drawn ahead of it, by at most half the margin, and a zoom\'s is not', () => {
    const before = { scale: 1, offsetX: 0, offsetY: 0 };

    assert.deepEqual(ledView({ scale: 1, offsetX: 30, offsetY: -500 }, before, 200),
        { scale: 1, offsetX: 60, offsetY: -600 });
    const zoomed = { scale: 2, offsetX: 30, offsetY: 5 };
    assert.deepEqual(ledView(zoomed, before, 200), zoomed);
});
