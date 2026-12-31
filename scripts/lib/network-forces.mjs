// Evens out the links of a network that starts from the map (#490): linked stations pull, all others push, so crowded
// areas grow and empty ones shrink while their neighbours stay the same. A large network is laid out coarse to fine
// (after Walshaw and Hu): neighbours are merged in pairs until few are left, those are moved, and each step back only
// tidies. Lengths are in links: a pair of merged stations keeps how many links long it is, so all levels aim for the
// same picture.
import { linkEnds } from './link-ends.mjs';
import { addRepulsion } from './repulsion.mjs';

const COARSEST = 8000;
// Merging that shrinks the network by less stops
const MAX_REMAINING = 0.9;
const REPULSION = 0.6;
const COARSEST_STEPS = 300;
const STEPS = 60;
const FINEST_STEPS = 120;
// The longest move of a step, in mean distances between a level's stations: small enough not to lose the map
const COARSEST_START = 0.2;
const START = 0.3;
const END = 0.01;

/** Moves the stations at `x`, `y`, which lie as on the map with links about 1 long. */
export function evenOutLinks(edges, x, y) {
    const finest = {
        x, y, edges, mass: new Float64Array(x.length).fill(1),
        length: new Float64Array(edges.length / 2).fill(1), weight: new Float64Array(edges.length / 2).fill(1),
    };
    const levels = [finest];
    while (levels.at(-1).x.length > COARSEST) {
        const merged = mergedInPairs(levels.at(-1));
        if (merged.x.length > MAX_REMAINING * levels.at(-1).x.length) break;
        levels.push(merged);
    }
    const spacingOf = level => Math.sqrt(x.length / level.x.length);
    const coarsest = levels.pop();
    applyForces(coarsest, spacingOf(coarsest), COARSEST_STEPS, COARSEST_START);
    let merged = coarsest;
    while (levels.length > 0) {
        const level = levels.pop();
        separatePairs(level, merged);
        applyForces(level, spacingOf(level), level === finest ? FINEST_STEPS : STEPS, START);
        merged = level;
    }
}

/**
 * The next coarser level: each node with a linked one, those with few links first, so that lines get shorter before
 * junctions merge. `pairs` holds each merged node's two, the second -1 for one that is alone, `reach` how far
 * each of the two lies from their middle.
 */
function mergedInPairs(level) {
    const { x, y, mass } = level;
    const { pairs, reach, mergedInto } = pairsOf(level);
    const count = pairs.length / 2;
    const merged = { pairs, reach, x: new Float64Array(count), y: new Float64Array(count),
        mass: new Float64Array(count), ...mergedLinks(level, mergedInto, reach) };
    for (let node = 0; node < x.length; node++) {
        merged.mass[mergedInto[node]] += mass[node];
        merged.x[mergedInto[node]] += x[node] * mass[node];
        merged.y[mergedInto[node]] += y[node] * mass[node];
    }
    for (let node = 0; node < count; node++) {
        merged.x[node] /= merged.mass[node];
        merged.y[node] /= merged.mass[node];
    }
    return merged;
}

function pairsOf({ x, edges, mass, length, weight }) {
    const ends = linkEnds(x.length, edges);
    const mergedInto = new Int32Array(x.length).fill(-1);
    const pairs = [];
    const reach = [];
    const order = Array.from(x.keys())
        .sort((a, b) => ends[a].length - ends[b].length || mass[a] - mass[b] || a - b);
    for (const node of order) {
        if (mergedInto[node] >= 0) continue;
        let joined = -1;
        let lowestCost = Infinity;
        for (const end of ends[node]) {
            const other = edges[end ^ 1];
            if (mergedInto[other] >= 0) continue;
            const cost = (mass[node] + mass[other]) * (2 + ends[other].length) / weight[end >> 1];
            if (cost >= lowestCost) continue;
            lowestCost = cost;
            joined = end;
        }
        const partner = joined < 0 ? -1 : edges[joined ^ 1];
        mergedInto[node] = reach.length;
        if (partner >= 0) mergedInto[partner] = reach.length;
        pairs.push(node, partner);
        reach.push(partner < 0 ? 0 : length[joined >> 1] / 2);
    }
    return { pairs, reach, mergedInto };
}

/** The links between merged nodes: as long as the way between their middles, as strong as the links they stand for. */
function mergedLinks({ edges, length, weight }, mergedInto, reach) {
    const links = new Map();
    for (let link = 0; link < length.length; link++) {
        const from = mergedInto[edges[2 * link]];
        const to = mergedInto[edges[2 * link + 1]];
        if (from === to) continue;
        const key = Math.min(from, to) * reach.length + Math.max(from, to);
        const merged = links.get(key) ?? { from, to, weight: 0, weightedLength: 0 };
        merged.weight += weight[link];
        merged.weightedLength += weight[link] * (reach[from] + length[link] + reach[to]);
        links.set(key, merged);
    }
    const all = [...links.values()];
    return {
        edges: Int32Array.from(all.flatMap(({ from, to }) => [from, to])),
        weight: Float64Array.from(all, link => link.weight),
        length: Float64Array.from(all, link => link.weightedLength / link.weight),
    };
}

/** Puts the nodes back on both sides of where they were merged, in the direction they lie in on the map. */
function separatePairs({ x, y }, merged) {
    merged.reach.forEach((reach, index) => {
        const [node, partner] = [merged.pairs[2 * index], merged.pairs[2 * index + 1]];
        const bearing = partner < 0 ? 0 : Math.atan2(y[partner] - y[node], x[partner] - x[node]);
        const [dx, dy] = [reach * Math.cos(bearing), reach * Math.sin(bearing)];
        x[node] = merged.x[index] - dx;
        y[node] = merged.y[index] - dy;
        if (partner < 0) return;
        x[partner] = merged.x[index] + dx;
        y[partner] = merged.y[index] + dy;
    });
}

/** Moves each node along its force, by a step that shrinks until the picture stands still. */
function applyForces(level, spacing, steps, start) {
    const { x, y } = level;
    const order = Int32Array.from(x.keys());
    const cooling = (END / start) ** (1 / steps);
    for (let step = 0, longest = start * spacing; step < steps; step++, longest *= cooling) {
        const fx = new Float64Array(x.length);
        const fy = new Float64Array(x.length);
        const stiffness = addPulls(level, fx, fy);
        addRepulsion(level, order, REPULSION, spacing / 20, fx, fy);
        for (let node = 0; node < x.length; node++) {
            const force = Math.sqrt(fx[node] ** 2 + fy[node] ** 2);
            if (force === 0) continue;
            // No further than half way to where its links would hold it, else it swings for ever
            const move = Math.min(longest, force / stiffness[node] / 2) / force;
            x[node] += fx[node] * move;
            y[node] += fy[node] * move;
        }
    }
}

/** Adds the links' pull, which grows with the square of the length. Returns how firmly the links hold each node. */
function addPulls({ x, y, edges, length, weight }, fx, fy) {
    const stiffness = new Float64Array(x.length);
    for (let link = 0; link < length.length; link++) {
        const from = edges[2 * link];
        const to = edges[2 * link + 1];
        const dx = x[to] - x[from];
        const dy = y[to] - y[from];
        const pull = weight[link] * Math.sqrt(dx * dx + dy * dy) / length[link] ** 2;
        fx[from] += dx * pull;
        fy[from] += dy * pull;
        fx[to] -= dx * pull;
        fy[to] -= dy * pull;
        stiffness[from] += pull;
        stiffness[to] += pull;
    }
    return stiffness;
}
