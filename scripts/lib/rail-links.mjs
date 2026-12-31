// The railway behind the network's links (#490). A train that skips stops makes a link of its own beside those of the
// trains that call everywhere: such chords pull a force layout into a ball.
import { adjacencyOf, degreesOf } from '../../frontend/js/network-embedding.js';
import { distanceKm } from '../../frontend/js/region-rules.js';

// How much longer than a chord the way over the stations beside it may be
const MAX_DETOUR = 1.35;
const EXTRA_KM = 1;

/**
 * The links without the chords: a chord is a link beside which a chain of shorter ones joins its ends. As only shorter
 * ones count, what was linked stays linked. A link of a station without coordinates always stays.
 */
export function railLinks(edges, coordinates) {
    const adjacency = adjacencyOf(degreesOf(coordinates.length, edges), edges);
    const kept = [];
    for (let link = 0; link < edges.length; link += 2) {
        const [from, to] = [edges[link], edges[link + 1]];
        const placed = coordinates[from] && coordinates[to];
        if (!placed || !hasWayBeside(from, to, adjacency, coordinates)) kept.push(from, to);
    }
    return Int32Array.from(kept);
}

function hasWayBeside(from, to, { offsets, neighbours }, coordinates) {
    const direct = distanceKm(coordinates[from], coordinates[to]);
    const limit = direct * MAX_DETOUR + EXTRA_KM;
    const wayTo = new Map([[from, 0]]);
    const queue = [from];
    for (const node of queue) {
        for (let edge = offsets[node]; edge < offsets[node + 1]; edge++) {
            const next = neighbours[edge];
            if (!coordinates[next]) continue;
            const step = distanceKm(coordinates[node], coordinates[next]);
            const way = wayTo.get(node) + step;
            if (step >= direct || way >= (wayTo.get(next) ?? Infinity)) continue;
            if (way + distanceKm(coordinates[next], coordinates[to]) > limit) continue;
            if (next === to) return true;
            wayTo.set(next, way);
            queue.push(next);
        }
    }
    return false;
}
