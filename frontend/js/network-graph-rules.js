import { normalized } from './util.js';

// View maths of the graph page's graph (#466). Positions are a Float32Array of x, y pairs from the layout;
// a view maps them to the canvas as `position * scale + offset`, with x and y swapped when it is `turned`.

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

// Turning the layout a quarter only pays when it fits at least this much larger, so a fit that follows the layout
// as it moves doesn't flip back and forth.
const TURN_GAIN = 1.15;
// Fitting a few stations stops at this scale instead of spreading them over the whole canvas.
const MAX_FIT_SCALE = 4;

/**
 * Fits the layout into the canvas, at most at MAX_FIT_SCALE, turned a quarter (`turned`: x and y swapped) when that
 * shows it larger and it may be.
 */
export function fitView(bounds, width, height, padding, mayTurn = true) {
    const scaleOf = (spanX, spanY) => Math.min(Math.max(1, width - 2 * padding) / Math.max(1, spanX),
        Math.max(1, height - 2 * padding) / Math.max(1, spanY));
    const spanX = bounds.maxX - bounds.minX;
    const spanY = bounds.maxY - bounds.minY;
    const turned = mayTurn && scaleOf(spanY, spanX) > TURN_GAIN * scaleOf(spanX, spanY);
    const scale = Math.min(MAX_FIT_SCALE, turned ? scaleOf(spanY, spanX) : scaleOf(spanX, spanY));
    const centreX = turned ? (bounds.minY + bounds.maxY) / 2 : (bounds.minX + bounds.maxX) / 2;
    const centreY = turned ? (bounds.minX + bounds.maxX) / 2 : (bounds.minY + bounds.maxY) / 2;
    return { scale, turned, offsetX: width / 2 - centreX * scale, offsetY: height / 2 - centreY * scale };
}

/** Zooms by `factor` within the scale limits, keeping the point under the canvas position (x, y) in place. */
export function zoomAt(view, x, y, factor, minScale, maxScale) {
    const scale = Math.min(maxScale, Math.max(minScale, view.scale * factor));
    const applied = scale / view.scale;
    return { ...view, scale, offsetX: x - (x - view.offsetX) * applied, offsetY: y - (y - view.offsetY) * applied };
}

/**
 * Where a picture of the canvas of `size`, taken at the view `from`, lies at the view `to`, which is turned the same
 * way.
 */
export function movedPicture(from, to, { width, height }) {
    const factor = to.scale / from.scale;
    return {
        x: to.offsetX - from.offsetX * factor, y: to.offsetY - from.offsetY * factor,
        width: width * factor, height: height * factor,
    };
}

// The worker's picture of the whole network reaches this share of the canvas's shorter side beyond each edge, so a
// swipe finds it there until the next picture comes
const MARGIN_SHARE = 0.5;
// 24 MB a picture, else it is drawn less fine
const MAX_PICTURE_PIXELS = 6e6;
// A picture is drawn anew once it is stretched this much, or a quarter of its margin is used up
const MAX_PICTURE_STRETCH = 1.2;

/** The margin of the worker's picture for a canvas of `size`, a whole number of device pixels. */
export function pictureMargin({ width, height }, pixelRatio) {
    return Math.round(MARGIN_SHARE * Math.min(width, height) * pixelRatio) / pixelRatio;
}

/** The pixels per CSS pixel of a picture of this size: the screen's, unless that takes too much memory. */
export function pictureRatio(width, height, pixelRatio) {
    return Math.min(pixelRatio, Math.sqrt(MAX_PICTURE_PIXELS / (width * height)));
}

/**
 * Whether the picture asked for last (`asked`: { view, hovered, width, height, led }, null for none) no longer does
 * for `now`: while a finger or button is `held`, small moves and zooms are left to the picture; at rest it is exact,
 * so one drawn ahead (`led`) is drawn again.
 */
export function needsPicture(asked, now, margin, held) {
    if (!asked || asked.hovered !== now.hovered || asked.width !== now.width || asked.height !== now.height) return true;
    const stretch = now.view.scale / asked.view.scale;
    const moved = Math.max(Math.abs(now.view.offsetX - asked.view.offsetX),
        Math.abs(now.view.offsetY - asked.view.offsetY));
    if (!held) return asked.led || stretch !== 1 || moved > 0;
    return stretch > MAX_PICTURE_STRETCH || stretch < 1 / MAX_PICTURE_STRETCH || moved > margin / 4;
}

/**
 * The view to draw during a pan: ahead of `view` by as much as it moved since `before`, the view at the last request,
 * at most half the margin. In whole CSS pixels, so that the picture stays sharp.
 */
export function ledView(view, before, margin) {
    if (view.scale !== before.scale) return view;
    const ahead = distance => Math.round(Math.max(-margin / 2, Math.min(margin / 2, distance)));
    return {
        ...view, offsetX: view.offsetX + ahead(view.offsetX - before.offsetX),
        offsetY: view.offsetY + ahead(view.offsetY - before.offsetY),
    };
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
 * The nodes to name, in order of priority: the hovered one (`focus`, { node, nodes } with its neighbours) and its
 * neighbours, else the best-linked of those in view. The hovered one comes first, else `centre`, which is named even
 * beyond the limit; a part may have no centre (-1).
 */
export function labelCandidates(visible, degrees, focus, centre, limit) {
    const candidates = focus ? [...focus.nodes] : labelledNodes(visible, degrees, limit);
    const first = focus ? focus.node : centre;
    if (first >= 0 && !candidates.includes(first)) candidates.push(first);
    return candidates.sort((a, b) => (b === first) - (a === first) || degrees[b] - degrees[a]);
}

/** The stations at most `maxDepth` links from `centre`. Returns the nodes, centre first, and the distance reached:
 * less than `maxDepth` when no station lies further out. */
export function neighbourhood({ offsets, neighbours }, centre, maxDepth) {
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
        if (ring.length === 0) break;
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

/** Stations whose folded name (`normalized` of `util`) contains the query: exact names first, then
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

/** The feed of a station ID, `<source>:<raw id>`. */
function sourceOf(stationId) {
    return stationId.slice(0, stationId.indexOf(':'));
}

/**
 * Colours the stations by feed: the `colourCount` feeds with the most of them get colours 0 to colourCount - 1, in
 * that order, all others colour `colourCount`. Returns each station's colour and the legend, most stations first,
 * the other feeds in one entry that lists them (`others`).
 */
export function feedColours(stationIds, colourCount) {
    const counts = new Map();
    for (const id of stationIds) counts.set(sourceOf(id), (counts.get(sourceOf(id)) ?? 0) + 1);
    const ranked = [...counts].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]));
    const colourOfSource = new Map(ranked.slice(0, colourCount).map(([source], colour) => [source, colour]));
    const colours = Uint8Array.from(stationIds, id => colourOfSource.get(sourceOf(id)) ?? colourCount);
    const legend = ranked.slice(0, colourCount).map(([source, count], colour) => ({ source, count, colour }));
    const others = ranked.slice(colourCount);
    if (others.length) {
        legend.push({ source: null, count: others.reduce((sum, [, count]) => sum + count, 0), colour: colourCount,
            others: others.map(([source, count]) => ({ source, count })) });
    }
    return { colours, legend };
}

/**
 * The links grouped by the colour they are drawn in, each group as consecutive index pairs: first the links between
 * two colours, then those inside colour 0 to `colourCount` (the shared one of the other feeds).
 */
export function linksByColour(edges, colours, colourCount) {
    const groups = Array.from({ length: colourCount + 2 }, () => []);
    for (let link = 0; link < edges.length; link += 2) {
        const from = edges[link];
        const to = edges[link + 1];
        groups[colours[from] === colours[to] ? colours[from] + 1 : 0].push(from, to);
    }
    return groups.map(pairs => Int32Array.from(pairs));
}

/**
 * Which labels to draw: `boxes` ({ left, top, right, bottom }) in order of priority, each kept unless it comes within
 * `clearance` of one kept before it, without one unless they overlap. Returns the kept indices.
 */
export function uncrowdedLabels(boxes, clearance = 0) {
    const kept = [];
    boxes.forEach((box, index) => {
        const overlaps = kept.some(other => box.left < boxes[other].right + clearance
            && boxes[other].left < box.right + clearance && box.top < boxes[other].bottom + clearance
            && boxes[other].top < box.bottom + clearance);
        if (!overlaps) kept.push(index);
    });
    return kept;
}
