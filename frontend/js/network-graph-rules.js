import { normalized } from './result-list-rules.js';

// View maths of the admin network graph (#325). Positions are a Float32Array of x, y pairs from the layout;
// a view maps them to the canvas as `position * scale + offset`.

export function boundsOf(positions) {
    if (positions.length === 0) return null;
    const bounds = { minX: Infinity, minY: Infinity, maxX: -Infinity, maxY: -Infinity };
    for (let index = 0; index < positions.length; index += 2) {
        bounds.minX = Math.min(bounds.minX, positions[index]);
        bounds.maxX = Math.max(bounds.maxX, positions[index]);
        bounds.minY = Math.min(bounds.minY, positions[index + 1]);
        bounds.maxY = Math.max(bounds.maxY, positions[index + 1]);
    }
    return bounds;
}

export function fitView(bounds, width, height, padding) {
    const scale = Math.min(Math.max(1, width - 2 * padding) / Math.max(1, bounds.maxX - bounds.minX),
        Math.max(1, height - 2 * padding) / Math.max(1, bounds.maxY - bounds.minY));
    return {
        scale,
        offsetX: width / 2 - (bounds.minX + bounds.maxX) / 2 * scale,
        offsetY: height / 2 - (bounds.minY + bounds.maxY) / 2 * scale,
    };
}

/** Zooms by `factor` within the scale limits, keeping the point under the canvas position (x, y) in place. */
export function zoomAt(view, x, y, factor, minScale, maxScale) {
    const scale = Math.min(maxScale, Math.max(minScale, view.scale * factor));
    const applied = scale / view.scale;
    return { scale, offsetX: x - (x - view.offsetX) * applied, offsetY: y - (y - view.offsetY) * applied };
}

/** The node nearest the layout point (x, y) within `maxDistance`, else -1. */
export function nearestNode(positions, x, y, maxDistance) {
    let nearest = -1;
    let nearestSquared = maxDistance * maxDistance;
    for (let index = 0; index < positions.length; index += 2) {
        const dx = positions[index] - x;
        const dy = positions[index + 1] - y;
        const squared = dx * dx + dy * dy;
        if (squared < nearestSquared) {
            nearest = index / 2;
            nearestSquared = squared;
        }
    }
    return nearest;
}

/** The `limit` best-linked of the given nodes, which get a label. */
export function labelledNodes(nodes, degrees, limit) {
    return nodes.length <= limit ? nodes : nodes.sort((a, b) => degrees[b] - degrees[a]).slice(0, limit);
}

/**
 * The stations at most `maxDepth` links from `centre`, whole rings of the same distance only, at most `maxNodes`
 * (the centre and its own neighbours always). Returns the nodes, centre first, and the distance reached.
 */
export function neighbourhood({ offsets, neighbours }, centre, maxDepth, maxNodes) {
    const nodes = [centre];
    const seen = new Set(nodes);
    let ringStart = 0;
    let depth = 0;
    while (depth < maxDepth && ringStart < nodes.length) {
        const ring = [];
        for (let index = ringStart; index < nodes.length; index++) {
            for (let edge = offsets[nodes[index]]; edge < offsets[nodes[index] + 1]; edge++) {
                if (seen.has(neighbours[edge])) continue;
                seen.add(neighbours[edge]);
                ring.push(neighbours[edge]);
            }
        }
        if (ring.length === 0 || (depth > 0 && nodes.length + ring.length > maxNodes)) break;
        ringStart = nodes.length;
        nodes.push(...ring);
        depth++;
    }
    return { nodes, depth };
}

/** The links among `nodes`, renumbered by their position there, as consecutive index pairs. */
export function subgraphEdges(edges, nodeCount, nodes) {
    const position = new Int32Array(nodeCount).fill(-1);
    nodes.forEach((node, index) => { position[node] = index; });
    const kept = [];
    for (let link = 0; link < edges.length; link += 2) {
        const from = position[edges[link]];
        const to = position[edges[link + 1]];
        if (from >= 0 && to >= 0) kept.push(from, to);
    }
    return Int32Array.from(kept);
}

/** Stations whose folded name (`normalized` of `result-list-rules`) contains the query: exact names first, then
 * names starting with it, each by links. */
export function findStations(foldedNames, degrees, query, limit) {
    const wanted = normalized(query).trim();
    if (!wanted) return [];
    const rank = index => foldedNames[index] === wanted ? 0 : foldedNames[index].startsWith(wanted) ? 1 : 2;
    const hits = [];
    foldedNames.forEach((name, index) => {
        if (name.includes(wanted)) hits.push(index);
    });
    return hits.sort((a, b) => rank(a) - rank(b) || degrees[b] - degrees[a]).slice(0, limit);
}
