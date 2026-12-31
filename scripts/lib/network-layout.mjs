// Where each station of the whole network lies (#488): each connected part laid out by the graph page's forces and the
// parts side by side. The one place that decides the picture; scripts/graph-layout.mjs reads and writes around it.
// The layout is the admin panel's from before #469, which #490 is to replace.
import { adjacencyOf, boxOf, degreesOf } from '../../frontend/js/network-embedding.js';
import { createLayout, isSettled, LINK_DISTANCE, stepLayout } from '../../frontend/js/network-layout.js';

// The whole network has too many stations to be untangled: the forces only tidy its start positions
const START_ALPHA = 0.05;
// Packed parts lie in rows about this much wider than high, like the canvas.
const PACKING_ASPECT = 1.6;
// Space between packed parts, in links: wide enough that parts never read as linked.
const PART_GAP_LINKS = 6;

/** `edges` holds each link as two consecutive station indices. Returns { x, y }, the same for the same input. */
export function layOutNetwork(nodeCount, edges) {
    const x = new Float64Array(nodeCount);
    const y = new Float64Array(nodeCount);
    const parts = partsOf(nodeCount, edges);
    for (const { nodes, links } of parts) {
        const layout = createLayout(nodes.length, links, START_ALPHA);
        while (!isSettled(layout)) stepLayout(layout);
        nodes.forEach((node, index) => {
            x[node] = layout.x[index];
            y[node] = layout.y[index];
        });
    }
    packParts(parts.map(part => part.nodes), x, y);
    return { x, y };
}

/**
 * The connected parts, largest first, each as its `nodes` and its `links`, which number the nodes by their place in
 * `nodes`. The breadth-first order puts linked nodes near each other.
 */
function partsOf(nodeCount, edges) {
    const { offsets, neighbours } = adjacencyOf(degreesOf(nodeCount, edges), edges);
    const partOf = new Int32Array(nodeCount).fill(-1);
    const indexOf = new Int32Array(nodeCount);
    const parts = [];
    for (let start = 0; start < nodeCount; start++) {
        if (partOf[start] >= 0) continue;
        partOf[start] = parts.length;
        const nodes = [start];
        for (let index = 0; index < nodes.length; index++) {
            indexOf[nodes[index]] = index;
            for (let edge = offsets[nodes[index]]; edge < offsets[nodes[index] + 1]; edge++) {
                if (partOf[neighbours[edge]] >= 0) continue;
                partOf[neighbours[edge]] = parts.length;
                nodes.push(neighbours[edge]);
            }
        }
        parts.push({ nodes, links: [] });
    }
    for (let link = 0; link < edges.length; link += 2) {
        parts[partOf[edges[link]]].links.push(indexOf[edges[link]], indexOf[edges[link + 1]]);
    }
    return parts.sort((a, b) => b.nodes.length - a.nodes.length);
}

/** Moves the parts into rows, left to right and largest first, PART_GAP_LINKS links apart, centred on the origin. */
function packParts(parts, x, y) {
    const gap = PART_GAP_LINKS * LINK_DISTANCE;
    const boxes = parts.map(nodes => boxOf(nodes, x, y));
    const area = boxes.reduce((sum, box) => sum + (box.maxX - box.minX + gap) * (box.maxY - box.minY + gap), 0);
    const rowWidth = boxes.reduce((widest, box) => Math.max(widest, box.maxX - box.minX),
        Math.sqrt(area * PACKING_ASPECT));
    let left = 0;
    let top = 0;
    let rowHeight = 0;
    const shifts = boxes.map(box => {
        const width = box.maxX - box.minX;
        if (left > 0 && left + width > rowWidth) {
            left = 0;
            top += rowHeight + gap;
            rowHeight = 0;
        }
        const shift = { dx: left - box.minX, dy: top - box.minY };
        left += width + gap;
        rowHeight = Math.max(rowHeight, box.maxY - box.minY);
        return shift;
    });
    parts.forEach((nodes, part) => {
        for (const node of nodes) {
            x[node] += shifts[part].dx - rowWidth / 2;
            y[node] += shifts[part].dy - (top + rowHeight) / 2;
        }
    });
}
