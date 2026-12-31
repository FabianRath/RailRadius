// Paints a laid-out part of the admin network graph on its canvas (#325) and finds what a pointer is on. A part
// brings its stations' degrees, colours, links and positions, and the view that places them.
import { labelledNodes, nearestNode, uncrowdedLabels } from './network-graph-rules.js';
import { cssVar } from './util.js';

const HIT_DISTANCE_PX = 8;
// A station's radius is NODE_RADIUS + NODE_RADIUS_PER_LINK * √links, so hubs stand out from through stations.
const NODE_RADIUS = 2.5;
const NODE_RADIUS_PER_LINK = 1.8;
const MIN_NODE_RADIUS_PX = 1;
// Below this a station is drawn as a square without outline: much cheaper than an arc and the same at that size.
const ROUND_NODE_RADIUS_PX = 2;
const NODE_OUTLINE_PX = 1.5;
// The groups (feeds, countries) with a colour of their own; the others share --graph-other.
export const GRAPH_COLOURS = ['--graph-1', '--graph-2', '--graph-3', '--graph-4', '--graph-5', '--graph-6', '--graph-7'];
const OTHER_FEEDS_COLOUR = '--graph-other';
const CENTRE_RING_PX = 3;
const HOVER_GLOW_PX = 14;
const LINK_ALPHA = 0.5;
const DIMMED_ALPHA = 0.08;
const FOCUS_LINK_PX = 1.5;
const LABEL_MIN_SCALE = 0.6;
const MAX_LABELS = 300;
const LABEL_GAP_PX = 3;
const LABEL_HALO_PX = 3;
const LABEL_LINE_PX = 15;
// A station with this many links or more, and the centre, are named in bold.
const HUB_DEGREE = 4;

/**
 * Draws a laid-out part over the cleared canvas of `size`, dimming all but `hoveredNode` (-1 for none) and its
 * neighbours. `nameOf(node)` names the part's stations.
 */
export function drawPart(context, size, part, hoveredNode, nameOf) {
    const focus = focusOf(part, hoveredNode);
    drawLinks(context, part, focus);
    const visible = drawStations(context, size, part, focus);
    drawCentre(context, part);
    drawLabels(context, part, focus, visible, nameOf);
}

/** Nothing laid out yet, as on the first visit to the tab: the layout's progress in the middle of the canvas. */
export function drawProgress(context, size, laying) {
    context.textAlign = 'center';
    context.textBaseline = 'middle';
    context.font = `14px ${cssVar('--font-ui')}`;
    context.fillStyle = cssVar('--muted');
    context.fillText(`Laying out ${laying.nodes.length.toLocaleString()} stations… `
        + `${Math.round(100 * laying.progress)} %`, size.width / 2, size.height / 2);
}

/** The node a pointer is on with its neighbours, which stay bright while everything else dims. */
function focusOf(part, node) {
    if (node < 0) return null;
    const { offsets, neighbours } = part.adjacency;
    return { node, nodes: new Set([node, ...neighbours.subarray(offsets[node], offsets[node + 1])]) };
}

function drawLinks(context, part, focus) {
    // A link inside one feed takes its colour, a link between feeds the neutral link colour
    const palette = [cssVar('--graph-link'), ...paletteOf()];
    part.linkGroups.forEach((pairs, group) => {
        strokeLinks(context, part, pairs, palette[group], focus ? DIMMED_ALPHA : LINK_ALPHA, 1);
    });
    if (focus) {
        const pairs = [...focus.nodes].flatMap(node => node === focus.node ? [] : [focus.node, node]);
        strokeLinks(context, part, pairs, cssVar('--text'), 1, FOCUS_LINK_PX);
    }
}

/** The feed colours in the order of `feedColours`, the shared one last. */
function paletteOf() {
    return [...GRAPH_COLOURS, OTHER_FEEDS_COLOUR].map(cssVar);
}

/** Strokes the links given as consecutive index pairs in one path. */
function strokeLinks(context, part, pairs, colour, alpha, widthPx) {
    context.beginPath();
    for (let link = 0; link < pairs.length; link += 2) {
        context.moveTo(screenX(part, pairs[link]), screenY(part, pairs[link]));
        context.lineTo(screenX(part, pairs[link + 1]), screenY(part, pairs[link + 1]));
    }
    context.globalAlpha = alpha;
    context.strokeStyle = colour;
    context.lineWidth = widthPx;
    context.stroke();
    context.globalAlpha = 1;
}

/** Draws the stations in view by colour, the focused ones over the dimmed rest, and returns those in view. */
function drawStations(context, size, part, focus) {
    const palette = paletteOf();
    const visible = [];
    // The stations in view by colour, apart from the hovered one; its neighbours are filled over the dimmed rest
    const rest = palette.map(() => []);
    const neighbours = palette.map(() => []);
    for (let node = 0; node < part.nodes.length; node++) {
        const radius = radiusOf(part, node);
        const x = screenX(part, node);
        const y = screenY(part, node);
        if (x < -radius || y < -radius || x > size.width + radius || y > size.height + radius) continue;
        visible.push(node);
        if (node === focus?.node) continue;
        const byColour = focus?.nodes.has(node) ? neighbours : rest;
        byColour[part.colours[node]].push(node);
    }
    const outline = cssVar('--board');
    palette.forEach((colour, index) => {
        fillStations(context, part, rest[index], colour, outline, focus ? DIMMED_ALPHA : 1);
        fillStations(context, part, neighbours[index], colour, outline, 1);
    });
    if (focus) {
        const colour = palette[part.colours[focus.node]];
        context.shadowColor = colour;
        context.shadowBlur = HOVER_GLOW_PX;
        fillStations(context, part, [focus.node], colour, outline, 1);
        context.shadowBlur = 0;
    }
    return visible;
}

/** Fills the stations, round ones with an outline in the background colour that sets them off from the links. */
function fillStations(context, part, nodes, colour, outline, alpha) {
    context.beginPath();
    let round = false;
    for (const node of nodes) {
        const radius = radiusOf(part, node);
        const x = screenX(part, node);
        const y = screenY(part, node);
        if (radius < ROUND_NODE_RADIUS_PX) {
            context.rect(x - radius, y - radius, 2 * radius, 2 * radius);
        } else {
            context.moveTo(x + radius, y);
            context.arc(x, y, radius, 0, 2 * Math.PI);
            round = true;
        }
    }
    context.globalAlpha = alpha;
    context.fillStyle = colour;
    context.fill();
    if (round) {
        context.strokeStyle = outline;
        context.lineWidth = NODE_OUTLINE_PX;
        context.stroke();
    }
    context.globalAlpha = 1;
}

function drawCentre(context, part) {
    const { centre } = part;
    if (centre < 0) return;
    context.beginPath();
    context.arc(screenX(part, centre), screenY(part, centre), radiusOf(part, centre) + CENTRE_RING_PX, 0, 2 * Math.PI);
    context.strokeStyle = cssVar('--text');
    context.lineWidth = 2;
    context.stroke();
}

/** Names the hovered station and its neighbours, else the best-linked stations in view, skipping any name that
 * would overlap one with more priority: the hovered station, the centre, then by links. */
function drawLabels(context, part, focus, visible, nameOf) {
    const candidates = focus ? [...focus.nodes]
        : part.view.scale >= (part.labelMinScale ?? LABEL_MIN_SCALE) ? labelledNodes(visible, part.degrees, MAX_LABELS) : [];
    const first = focus ? focus.node : part.centre;
    if (first >= 0 && !candidates.includes(first)) candidates.push(first);
    candidates.sort((a, b) => (b === first) - (a === first) || part.degrees[b] - part.degrees[a]);
    const font = cssVar('--font-ui');
    const labels = candidates.map(node => {
        context.font = labelFont(part, node, font);
        const name = nameOf(node);
        const halfWidth = context.measureText(name).width / 2;
        const x = screenX(part, node);
        const y = screenY(part, node) + radiusOf(part, node) + LABEL_GAP_PX;
        const box = { left: x - halfWidth, top: y, right: x + halfWidth, bottom: y + LABEL_LINE_PX };
        return { node, name, x, y, box };
    });
    context.textAlign = 'center';
    context.textBaseline = 'top';
    // A halo in the background colour keeps a name readable over the links behind it
    context.lineJoin = 'round';
    context.lineWidth = LABEL_HALO_PX;
    context.strokeStyle = cssVar('--board');
    context.fillStyle = cssVar('--text');
    for (const index of uncrowdedLabels(labels.map(label => label.box))) {
        const { node, name, x, y } = labels[index];
        context.font = labelFont(part, node, font);
        context.strokeText(name, x, y);
        context.fillText(name, x, y);
    }
}

function labelFont(part, node, font) {
    return part.degrees[node] >= HUB_DEGREE || node === part.centre ? `600 13px ${font}` : `12px ${font}`;
}

/** Better-linked stations are bigger, as in Obsidian's graph. Zooming in past scale 1 lengthens the links but
 * no longer grows the stations, so their names fit between them. */
function radiusOf(part, node) {
    const radius = NODE_RADIUS + NODE_RADIUS_PER_LINK * Math.sqrt(part.degrees[node]);
    return Math.max(MIN_NODE_RADIUS_PX, radius * Math.min(1, part.view.scale));
}

export function screenX({ positions, view }, node) {
    return positions[2 * node + (view.turned ? 1 : 0)] * view.scale + view.offsetX;
}

export function screenY({ positions, view }, node) {
    return positions[2 * node + (view.turned ? 0 : 1)] * view.scale + view.offsetY;
}

/** The part's station within `hitPx` of the canvas point, else -1. */
export function nodeAt({ positions, view }, point, hitPx = HIT_DISTANCE_PX) {
    const across = (point.x - view.offsetX) / view.scale;
    const down = (point.y - view.offsetY) / view.scale;
    return nearestNode(positions, view.turned ? down : across, view.turned ? across : down,
        hitPx / view.scale);
}
