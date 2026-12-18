// Force-directed layout of the admin network graph (#325), after d3-force: links pull their stations to
// LINK_DISTANCE and every station pushes every other away (Barnes-Hut quadtree, so ~n log n per tick). It starts
// from `network-embedding`'s positions, so the forces only tidy the shape. DOM-free, for the worker and the tests.

import { adjacencyOf, startPositions } from './network-embedding.js';

const LINK_DISTANCE = 30;
const CHARGE = -30;
const THETA_SQUARED = 0.81;
const MIN_DISTANCE_SQUARED = 1;
// Stations push only those nearby apart: unlimited, the pushes of tens of thousands of stations blow the network
// up into a ball and lose the shape it starts with.
const MAX_DISTANCE_SQUARED = (8 * LINK_DISTANCE) ** 2;
// Stations closer than this push each other apart regardless of heat, as d3's forceCollide, so a hub's many
// neighbours get room around it instead of a tight star.
const COLLIDE_DISTANCE = 24;
const COLLIDE_STRENGTH = 0.7;
const VELOCITY_KEPT = 0.6;
const ALPHA_MIN = 0.001;
// d3's cooling: from alpha 1 the layout settles in 300 ticks.
const ALPHA_DECAY = 1 - Math.pow(ALPHA_MIN, 1 / 300);
const DRAG_ALPHA = 0.1;
const MAX_TREE_DEPTH = 32;
const JIGGLE = 1e-6;

export function degreesOf(nodeCount, edges) {
    const degrees = new Uint32Array(nodeCount);
    for (const node of edges) degrees[node]++;
    return degrees;
}

/**
 * `edges` holds each link as two consecutive node indices. `startAlpha` is how hot the forces start, 1 at most: hot
 * untangles a neighbourhood, while the whole network has too many stations for that and only gets its start
 * positions tidied.
 */
export function createLayout(nodeCount, edges, startAlpha) {
    const degrees = degreesOf(nodeCount, edges);
    const linkCount = edges.length / 2;
    const strength = new Float64Array(linkCount);
    const bias = new Float64Array(linkCount);
    for (let link = 0; link < linkCount; link++) {
        const from = degrees[edges[2 * link]];
        const to = degrees[edges[2 * link + 1]];
        // d3 weakens a link by its busier end's links, 1 / min; the square root keeps links between hubs short
        strength[link] = 1 / Math.sqrt(Math.min(from, to));
        bias[link] = from / (from + to);
    }
    const { x, y } = startPositions(adjacencyOf(degrees, edges), nodeCount, LINK_DISTANCE);
    return {
        nodeCount, edges, strength, bias, x, y,
        vx: new Float64Array(nodeCount),
        vy: new Float64Array(nodeCount),
        pinned: -1, pinX: 0, pinY: 0,
        alpha: startAlpha, alphaTarget: 0,
        order: Int32Array.from({ length: nodeCount }, (_, node) => node),
        tree: newTree(Math.max(16, 2 * nodeCount)),
        stack: new Int32Array(4 * MAX_TREE_DEPTH + 4),
    };
}

export function isSettled(layout) {
    return layout.alpha < ALPHA_MIN;
}

/** Holds one node where the pointer drags it and keeps the layout moving around it. */
export function pinNode(layout, node, x, y) {
    layout.pinned = node;
    layout.pinX = x;
    layout.pinY = y;
    layout.alphaTarget = DRAG_ALPHA;
    layout.alpha = Math.max(layout.alpha, DRAG_ALPHA);
}

export function releaseNode(layout) {
    layout.pinned = -1;
    layout.alphaTarget = 0;
}

export function stepLayout(layout) {
    layout.alpha += (layout.alphaTarget - layout.alpha) * ALPHA_DECAY;
    applyLinks(layout);
    applyRepulsion(layout);
    const { x, y, vx, vy } = layout;
    for (let node = 0; node < layout.nodeCount; node++) {
        vx[node] *= VELOCITY_KEPT;
        vy[node] *= VELOCITY_KEPT;
        x[node] += vx[node];
        y[node] += vy[node];
    }
    if (layout.pinned >= 0) {
        x[layout.pinned] = layout.pinX;
        y[layout.pinned] = layout.pinY;
        vx[layout.pinned] = 0;
        vy[layout.pinned] = 0;
    }
}

function applyLinks({ edges, strength, bias, x, y, vx, vy, alpha }) {
    for (let link = 0; link < strength.length; link++) {
        const source = edges[2 * link];
        const target = edges[2 * link + 1];
        let dx = x[target] + vx[target] - x[source] - vx[source] || JIGGLE;
        let dy = y[target] + vy[target] - y[source] - vy[source] || JIGGLE;
        const length = Math.sqrt(dx * dx + dy * dy);
        const pull = (length - LINK_DISTANCE) / length * alpha * strength[link];
        dx *= pull;
        dy *= pull;
        vx[target] -= dx * bias[link];
        vy[target] -= dy * bias[link];
        vx[source] += dx * (1 - bias[link]);
        vy[source] += dy * (1 - bias[link]);
    }
}

function applyRepulsion(layout) {
    if (layout.nodeCount < 2) return;
    buildTree(layout);
    const { x, y, vx, vy, alpha, order, tree, stack } = layout;
    for (let node = 0; node < layout.nodeCount; node++) {
        let pushX = 0;
        let pushY = 0;
        let top = 0;
        stack[top++] = 0;
        while (top > 0) {
            const quad = stack[--top];
            const dx = tree.massX[quad] - x[node];
            const dy = tree.massY[quad] - y[node];
            const distanceSquared = dx * dx + dy * dy;
            const size = tree.size[quad];
            const reach = Math.sqrt(MAX_DISTANCE_SQUARED) + size * Math.SQRT2;
            if (distanceSquared > reach * reach) continue;
            if (size * size < THETA_SQUARED * distanceSquared) {
                if (distanceSquared > MAX_DISTANCE_SQUARED) continue;
                const push = tree.count[quad] * CHARGE * alpha / distanceSquared;
                pushX += dx * push;
                pushY += dy * push;
            } else if (tree.leaf[quad]) {
                for (let position = tree.start[quad]; position < tree.end[quad]; position++) {
                    const other = order[position];
                    if (other === node) continue;
                    const ox = x[other] - x[node] || JIGGLE * (other - node);
                    const oy = y[other] - y[node] || JIGGLE * (other - node);
                    const squared = ox * ox + oy * oy;
                    if (squared > MAX_DISTANCE_SQUARED) continue;
                    const near = squared < MIN_DISTANCE_SQUARED ? Math.sqrt(MIN_DISTANCE_SQUARED * squared) : squared;
                    const push = CHARGE * alpha / near;
                    pushX += ox * push;
                    pushY += oy * push;
                    if (squared >= COLLIDE_DISTANCE * COLLIDE_DISTANCE) continue;
                    const distance = Math.sqrt(squared);
                    // Half each, as the pair is visited from both stations
                    const overlap = (COLLIDE_DISTANCE - distance) / distance * COLLIDE_STRENGTH / 2;
                    pushX -= ox * overlap;
                    pushY -= oy * overlap;
                }
            } else {
                for (let child = 4 * quad; child < 4 * quad + 4; child++) {
                    if (tree.children[child] >= 0) stack[top++] = tree.children[child];
                }
            }
        }
        vx[node] += pushX;
        vy[node] += pushY;
    }
}

function newTree(capacity) {
    return {
        length: 0,
        massX: new Float64Array(capacity),
        massY: new Float64Array(capacity),
        size: new Float64Array(capacity),
        count: new Int32Array(capacity),
        start: new Int32Array(capacity),
        end: new Int32Array(capacity),
        leaf: new Uint8Array(capacity),
        children: new Int32Array(4 * capacity),
    };
}

function growTree(tree) {
    const grown = newTree(2 * tree.size.length);
    for (const key of Object.keys(grown)) {
        if (key !== 'length') grown[key].set(tree[key]);
    }
    grown.length = tree.length;
    return grown;
}

function buildTree(layout) {
    const { x, y } = layout;
    let minX = Infinity;
    let minY = Infinity;
    let maxX = -Infinity;
    let maxY = -Infinity;
    for (let node = 0; node < layout.nodeCount; node++) {
        minX = Math.min(minX, x[node]);
        minY = Math.min(minY, y[node]);
        maxX = Math.max(maxX, x[node]);
        maxY = Math.max(maxY, y[node]);
    }
    layout.tree.length = 0;
    buildQuad(layout, 0, layout.nodeCount, minX, minY, Math.max(maxX - minX, maxY - minY, 1), 0);
}

function buildQuad(layout, start, end, left, top, size, depth) {
    if (layout.tree.length === layout.tree.size.length) layout.tree = growTree(layout.tree);
    const quad = layout.tree.length++;
    const { x, y, order } = layout;
    let sumX = 0;
    let sumY = 0;
    for (let position = start; position < end; position++) {
        sumX += x[order[position]];
        sumY += y[order[position]];
    }
    const tree = layout.tree;
    tree.massX[quad] = sumX / (end - start);
    tree.massY[quad] = sumY / (end - start);
    tree.size[quad] = size;
    tree.count[quad] = end - start;
    tree.start[quad] = start;
    tree.end[quad] = end;
    tree.leaf[quad] = end - start === 1 || depth === MAX_TREE_DEPTH ? 1 : 0;
    tree.children.fill(-1, 4 * quad, 4 * quad + 4);
    if (tree.leaf[quad]) return quad;
    const half = size / 2;
    const middleX = left + half;
    const middleY = top + half;
    const splitX = partition(order, start, end, x, middleX);
    const bounds = [start, partition(order, start, splitX, y, middleY), splitX,
        partition(order, splitX, end, y, middleY), end];
    for (let child = 0; child < 4; child++) {
        if (bounds[child] === bounds[child + 1]) continue;
        const childQuad = buildQuad(layout, bounds[child], bounds[child + 1],
            child < 2 ? left : middleX, child % 2 === 0 ? top : middleY, half, depth + 1);
        layout.tree.children[4 * quad + child] = childQuad;
    }
    return quad;
}

/** Moves the nodes whose coordinate is below `pivot` to the front of the range; returns where the rest start. */
function partition(order, start, end, coordinates, pivot) {
    let split = start;
    for (let position = start; position < end; position++) {
        const node = order[position];
        if (coordinates[node] >= pivot) continue;
        order[position] = order[split];
        order[split++] = node;
    }
    return split;
}
