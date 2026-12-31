// How the stations of a layout push each other apart (#490): each pushes every other with the square of the distance,
// summed over a quadtree, in which a crowd far away counts as one (Barnes and Hut). The graph page's forces
// (`network-layout.js`) reach only as far as a few links and know no merged stations.
import { boxOf } from '../../frontend/js/network-embedding.js';
import { partition } from '../../frontend/js/network-layout.js';

const LEAF_SIZE = 6;
// Stations at the same place would divide for ever
const MAX_DEPTH = 40;

/**
 * Adds to forces `fx`, `fy` what pushes each node of `level` ({ x, y, mass }), `strength` for two of mass 1 at distance
 * 1. Those closer than `nearest` push as if they were that far apart. `order` holds all nodes; it is sorted by place,
 * so that handing it in again saves work.
 */
export function addRepulsion({ x, y, mass }, order, strength, nearest, fx, fy) {
    const box = boxOf(order, x, y);
    const size = Math.max(box.maxX - box.minX, box.maxY - box.minY, nearest);
    const level = { x, y, mass, order, nearest };
    const root = quadOf(level, 0, order.length, box.minX, box.minY, size, 0);
    const push = { x: 0, y: 0 };
    for (const node of order) {
        push.x = 0;
        push.y = 0;
        addPush(level, root, node, push);
        fx[node] += strength * mass[node] * push.x;
        fy[node] += strength * mass[node] * push.y;
    }
}

function addPush(level, quad, node, push) {
    const { x, y, mass, order, nearest } = level;
    const dx = x[node] - quad.x;
    const dy = y[node] - quad.y;
    const distance = Math.sqrt(dx * dx + dy * dy);
    if (quad.size < distance) {
        const strength = quad.mass / (distance * distance * distance);
        push.x += dx * strength;
        push.y += dy * strength;
    } else if (quad.children) {
        for (const child of quad.children) addPush(level, child, node, push);
    } else {
        for (let position = quad.start; position < quad.end; position++) {
            const other = order[position];
            if (other === node) continue;
            // Two at the same place part to the left and right
            const ox = x[node] - x[other] || (node - other) * Number.EPSILON;
            const oy = y[node] - y[other];
            const apart = Math.sqrt(ox * ox + oy * oy);
            const strength = mass[other] / (apart * Math.max(apart, nearest) ** 2);
            push.x += ox * strength;
            push.y += oy * strength;
        }
    }
}

/** The square of `size` at (left, top) with the nodes from `start` to `end` of `order`, which it sorts by quarter. */
function quadOf(level, start, end, left, top, size, depth) {
    const { x, y, mass, order } = level;
    const quad = { x: 0, y: 0, mass: 0, size, start, end, children: null };
    for (let position = start; position < end; position++) {
        const node = order[position];
        quad.x += mass[node] * x[node];
        quad.y += mass[node] * y[node];
        quad.mass += mass[node];
    }
    quad.x /= quad.mass;
    quad.y /= quad.mass;
    if (end - start <= LEAF_SIZE || depth === MAX_DEPTH) return quad;
    const half = size / 2;
    const middle = partition(order, start, end, x, left + half);
    quad.children = [[start, middle, left], [middle, end, left + half]].flatMap(([from, to, quarterLeft]) => {
        const split = partition(order, from, to, y, top + half);
        return [[from, split, top], [split, to, top + half]].filter(([first, last]) => first < last)
            .map(([first, last, quarterTop]) => quadOf(level, first, last, quarterLeft, quarterTop, half, depth + 1));
    });
    return quad;
}
