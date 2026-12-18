import { fetchAdminNetworkGraph } from './api.js';
import { adjacencyOf } from './network-embedding.js';
import { degreesOf } from './network-layout.js';
import {
    boundsOf, feedColours, findStations, fitView, labelledNodes, nearestNode, neighbourhood, subgraphEdges,
    uncrowdedLabels, zoomAt,
} from './network-graph-rules.js';
import { normalized } from './result-list-rules.js';
import { cssVar, escapeHtml } from './util.js';

// A neighbourhood larger than this would be the unreadable whole network again and take long to lay out.
const MAX_NEIGHBOURHOOD_STATIONS = 3000;
const NEIGHBOURHOOD_START_ALPHA = 1;
const WHOLE_NETWORK_START_ALPHA = 0.05;
const STATION_SUGGESTIONS = 20;
const ZOOM_FACTOR = 1.2;
const MIN_SCALE = 0.005;
const MAX_SCALE = 20;
// Fitting a few stations stops at this scale instead of spreading them over the whole canvas.
const MAX_FIT_SCALE = 4;
const FIT_PADDING_PX = 40;
const HIT_DISTANCE_PX = 8;
// A press that moves less than this is a click, which centres the graph on the station.
const CLICK_DISTANCE_PX = 4;
// A station's radius is NODE_RADIUS + NODE_RADIUS_PER_LINK * √links, so hubs stand out from through stations.
const NODE_RADIUS = 2.5;
const NODE_RADIUS_PER_LINK = 1.8;
const MIN_NODE_RADIUS_PX = 1;
// Below this a station is drawn as a square without outline: much cheaper than an arc and the same at that size.
const ROUND_NODE_RADIUS_PX = 2;
const NODE_OUTLINE_PX = 1.5;
// The feeds with their own colour; the others share --graph-other.
const FEED_COLOURS = ['--graph-1', '--graph-2', '--graph-3', '--graph-4', '--graph-5', '--graph-6', '--graph-7'];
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
const HOVER_HINT = 'Hover over a station for details.';

const canvas = document.getElementById('networkGraphCanvas');
const context = canvas.getContext('2d');
const status = document.getElementById('networkGraphStatus');
const hoverStatus = document.getElementById('networkGraphHover');
const form = document.getElementById('networkGraphForm');
const stationInput = document.getElementById('networkGraphStation');
const stationList = document.getElementById('networkGraphStations');
const depthInput = document.getElementById('networkGraphDepth');
const refreshButton = document.getElementById('networkGraphRefresh');
const legend = document.getElementById('networkGraphLegend');
const graphView = document.getElementById('networkGraphView');
const fullscreenButton = document.getElementById('networkGraphFullscreen');

// The loaded network, and the part of it on the canvas: `nodes` maps a shown node to its network station.
let network = null;
let shown = null;
let suggestions = new Map();
let worker = null;
let positions = new Float32Array(0);
let settled = false;
let view = { scale: 1, offsetX: 0, offsetY: 0, turned: false };
// Until the visitor moves the view it follows the layout as it spreads out.
let followLayout = true;
let press = null;
let draggedNode = -1;
let hoveredNode = -1;
let drawPending = false;
let canvasSize = { width: 0, height: 0 };

export function initNetworkGraph() {
    refreshButton.addEventListener('click', refreshNetworkGraph);
    form.addEventListener('submit', event => {
        event.preventDefault();
        showTypedStation();
    });
    stationInput.addEventListener('input', suggestStations);
    document.getElementById('networkGraphWhole').addEventListener('click', showWholeNetwork);
    document.getElementById('networkGraphFit').addEventListener('click', () => {
        followLayout = true;
        fitNetwork();
    });
    fullscreenButton.addEventListener('click', toggleFullscreen);
    document.addEventListener('fullscreenchange', () => {
        fullscreenButton.textContent = document.fullscreenElement === graphView ? 'Exit fullscreen' : 'Fullscreen';
    });
    canvas.addEventListener('pointerdown', startPointer);
    canvas.addEventListener('pointermove', movePointer);
    canvas.addEventListener('pointerup', endPointer);
    canvas.addEventListener('pointercancel', endPointer);
    canvas.addEventListener('pointerleave', () => setHoveredNode(-1));
    canvas.addEventListener('wheel', zoomAtPointer, { passive: false });
    new ResizeObserver(resizeCanvas).observe(canvas);
}

export function showNetworkGraph() {
    if (network === null) refreshNetworkGraph();
}

function toggleFullscreen() {
    if (document.fullscreenElement) {
        document.exitFullscreen();
    } else {
        graphView.requestFullscreen().catch(error => {
            status.textContent = `Fullscreen is not available: ${error.message}`;
        });
    }
}

async function refreshNetworkGraph() {
    refreshButton.disabled = true;
    status.textContent = 'Loading network graph…';
    const centre = shown?.centre >= 0 ? stationOf(shown.centre).id : null;
    network = null;
    show(null);
    try {
        loadNetwork(await fetchAdminNetworkGraph());
        const kept = network.stations.findIndex(station => station.id === centre);
        showNeighbourhood(kept >= 0 ? kept : bestLinkedStation());
    } catch (error) {
        status.textContent = `Network graph failed to load: ${error.message}`;
    } finally {
        refreshButton.disabled = false;
    }
}

function loadNetwork({ stations, connections }) {
    const edges = new Int32Array(2 * connections.length);
    connections.forEach(({ from, to }, link) => {
        edges[2 * link] = from;
        edges[2 * link + 1] = to;
    });
    const degrees = degreesOf(stations.length, edges);
    network = {
        stations, edges, degrees,
        adjacency: adjacencyOf(degrees, edges),
        foldedNames: stations.map(station => normalized(station.name)),
    };
}

function bestLinkedStation() {
    return network.degrees.reduce((best, degree, node) => degree > network.degrees[best] ? node : best, 0);
}

function suggestStations() {
    if (!network) return;
    suggestions = new Map();
    const nodes = findStations(network.foldedNames, network.degrees, stationInput.value, STATION_SUGGESTIONS);
    stationList.replaceChildren(...nodes.map(node => {
        const option = document.createElement('option');
        option.value = `${network.stations[node].name} (${network.stations[node].id})`;
        suggestions.set(option.value, node);
        return option;
    }));
}

function showTypedStation() {
    if (!network) return;
    const node = suggestions.get(stationInput.value)
        ?? findStations(network.foldedNames, network.degrees, stationInput.value, 1)[0];
    if (node === undefined) {
        status.textContent = `No station matches “${stationInput.value}”.`;
        return;
    }
    showNeighbourhood(node);
}

function showNeighbourhood(centre) {
    const depth = Math.min(Number(depthInput.max), Math.max(1, Math.round(Number(depthInput.value)) || 1));
    depthInput.value = depth;
    stationInput.value = network.stations[centre].name;
    const reached = neighbourhood(network.adjacency, centre, depth, MAX_NEIGHBOURHOOD_STATIONS);
    const others = reached.nodes.length - 1;
    const limited = reached.depth < depth ? ` (more than ${MAX_NEIGHBOURHOOD_STATIONS.toLocaleString()} stations `
        + `further out)` : '';
    show({
        nodes: reached.nodes,
        edges: subgraphEdges(network.edges, network.stations.length, reached.nodes),
        centre: 0,
        title: `${network.stations[centre].name} and the ${others.toLocaleString()} `
            + `${others === 1 ? 'station' : 'stations'} up to ${reached.depth} `
            + `${reached.depth === 1 ? 'link' : 'links'} away${limited}`,
    }, NEIGHBOURHOOD_START_ALPHA);
}

function showWholeNetwork() {
    if (!network) return;
    show({
        nodes: Array.from(network.stations, (_, node) => node),
        edges: network.edges,
        centre: -1,
        title: `Whole network: ${network.stations.length.toLocaleString()} stations`,
    }, WHOLE_NETWORK_START_ALPHA);
}

/** Puts `part` on the canvas and lays it out in a new worker, or clears the canvas for null. */
function show(part, startAlpha) {
    worker?.terminate();
    worker = null;
    positions = new Float32Array(0);
    hoveredNode = -1;
    draggedNode = -1;
    press = null;
    hoverStatus.textContent = HOVER_HINT;
    shown = part;
    requestDraw();
    if (!part) {
        legend.replaceChildren();
        return;
    }
    part.degrees = degreesOf(part.nodes.length, part.edges);
    part.adjacency = adjacencyOf(part.degrees, part.edges);
    Object.assign(part, feedColours(part.nodes.map(node => network.stations[node].id), FEED_COLOURS.length));
    showLegend(part.legend);
    settled = false;
    followLayout = true;
    showGraphStatus();
    worker = new Worker(new URL('./network-layout-worker.js', import.meta.url), { type: 'module' });
    worker.onmessage = ({ data }) => {
        positions = data.positions;
        if (settled !== data.settled) {
            settled = data.settled;
            showGraphStatus();
        }
        if (followLayout) fitNetwork();
        else requestDraw();
    };
    worker.onerror = event => {
        status.textContent = `Network layout failed: ${event.message}`;
    };
    worker.postMessage({ type: 'start', nodeCount: part.nodes.length, edges: part.edges, startAlpha });
}

function showLegend(feeds) {
    legend.innerHTML = feeds.map(({ source, feeds: otherFeeds, count, colour }) => '<li>'
        + `<span class="graph-swatch graph-swatch-${colour}"></span>`
        + escapeHtml(source ?? `${otherFeeds} other ${otherFeeds === 1 ? 'feed' : 'feeds'}`)
        + `<span class="legend-count">${count.toLocaleString()}</span></li>`).join('');
}

function showGraphStatus() {
    status.textContent = `${shown.title} · ${(shown.edges.length / 2).toLocaleString()} links · `
        + (settled ? 'layout settled' : 'laying out…');
}

function resizeCanvas() {
    const { width, height } = canvas.getBoundingClientRect();
    if (width === 0 || height === 0) return;
    const pixelRatio = window.devicePixelRatio || 1;
    canvas.width = Math.round(width * pixelRatio);
    canvas.height = Math.round(height * pixelRatio);
    context.setTransform(pixelRatio, 0, 0, pixelRatio, 0, 0);
    // Keeps the centre of what was in view in the centre.
    view.offsetX += (width - canvasSize.width) / 2;
    view.offsetY += (height - canvasSize.height) / 2;
    canvasSize = { width, height };
    if (followLayout) fitNetwork();
    else requestDraw();
}

function fitNetwork() {
    const bounds = boundsOf(positions);
    if (bounds) {
        const fitted = fitView(bounds, canvasSize.width, canvasSize.height, FIT_PADDING_PX);
        view = fitted.scale <= MAX_FIT_SCALE ? fitted
            : zoomAt(fitted, canvasSize.width / 2, canvasSize.height / 2, MAX_FIT_SCALE / fitted.scale, 0, Infinity);
    }
    requestDraw();
}

function requestDraw() {
    if (drawPending) return;
    drawPending = true;
    requestAnimationFrame(() => {
        drawPending = false;
        draw();
    });
}

function draw() {
    context.clearRect(0, 0, canvasSize.width, canvasSize.height);
    if (!shown || positions.length === 0) return;
    const focus = focusOf(hoveredNode >= 0 ? hoveredNode : draggedNode);
    drawLinks(focus);
    const visible = drawStations(focus);
    drawCentre();
    drawLabels(focus, visible);
}

/** The node a pointer is on with its neighbours, which stay bright while everything else dims. */
function focusOf(node) {
    if (node < 0) return null;
    const { offsets, neighbours } = shown.adjacency;
    return { node, nodes: new Set([node, ...neighbours.subarray(offsets[node], offsets[node + 1])]) };
}

function drawLinks(focus) {
    const palette = paletteOf();
    const { colours } = shown;
    // A link inside one feed takes its colour, a link between feeds the neutral link colour (-1).
    const colourOfLink = (from, to) => colours[from] === colours[to] ? colours[from] : -1;
    for (let colour = -1; colour < palette.length; colour++) {
        strokeLinks((from, to) => colourOfLink(from, to) === colour,
            colour < 0 ? cssVar('--graph-link') : palette[colour], focus ? DIMMED_ALPHA : LINK_ALPHA, 1);
    }
    if (focus) {
        strokeLinks((from, to) => from === focus.node || to === focus.node, cssVar('--text'), 1, FOCUS_LINK_PX);
    }
}

/** The feed colours in the order of `feedColours`, the shared one last. */
function paletteOf() {
    return [...FEED_COLOURS, OTHER_FEEDS_COLOUR].map(cssVar);
}

function strokeLinks(include, colour, alpha, widthPx) {
    const { edges } = shown;
    context.beginPath();
    for (let link = 0; link < edges.length; link += 2) {
        const from = edges[link];
        const to = edges[link + 1];
        if (!include(from, to)) continue;
        context.moveTo(screenX(from), screenY(from));
        context.lineTo(screenX(to), screenY(to));
    }
    context.globalAlpha = alpha;
    context.strokeStyle = colour;
    context.lineWidth = widthPx;
    context.stroke();
    context.globalAlpha = 1;
}

/** Draws the stations in view by colour, the focused ones over the dimmed rest, and returns those in view. */
function drawStations(focus) {
    const visible = [];
    for (let node = 0; node < shown.nodes.length; node++) {
        const radius = radiusOf(node);
        const x = screenX(node);
        const y = screenY(node);
        if (x < -radius || y < -radius || x > canvasSize.width + radius || y > canvasSize.height + radius) continue;
        visible.push(node);
    }
    const palette = paletteOf();
    const outline = cssVar('--board');
    palette.forEach((colour, index) => {
        const nodes = visible.filter(node => shown.colours[node] === index);
        if (focus) {
            fillStations(nodes.filter(node => !focus.nodes.has(node)), colour, outline, DIMMED_ALPHA);
            fillStations(nodes.filter(node => focus.nodes.has(node) && node !== focus.node), colour, outline, 1);
        } else {
            fillStations(nodes, colour, outline, 1);
        }
    });
    if (focus) {
        const colour = palette[shown.colours[focus.node]];
        context.shadowColor = colour;
        context.shadowBlur = HOVER_GLOW_PX;
        fillStations([focus.node], colour, outline, 1);
        context.shadowBlur = 0;
    }
    return visible;
}

/** Fills the stations, round ones with an outline in the background colour that sets them off from the links. */
function fillStations(nodes, colour, outline, alpha) {
    context.beginPath();
    let round = false;
    for (const node of nodes) {
        const radius = radiusOf(node);
        const x = screenX(node);
        const y = screenY(node);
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

function drawCentre() {
    if (shown.centre < 0) return;
    context.beginPath();
    context.arc(screenX(shown.centre), screenY(shown.centre), radiusOf(shown.centre) + CENTRE_RING_PX, 0, 2 * Math.PI);
    context.strokeStyle = cssVar('--text');
    context.lineWidth = 2;
    context.stroke();
}

/** Names the hovered station and its neighbours, else the best-linked stations in view, skipping any name that
 * would overlap one with more priority: the hovered station, the centre, then by links. */
function drawLabels(focus, visible) {
    const candidates = focus ? [...focus.nodes]
        : view.scale >= LABEL_MIN_SCALE ? labelledNodes(visible, shown.degrees, MAX_LABELS) : [];
    const first = focus ? focus.node : shown.centre;
    if (first >= 0 && !candidates.includes(first)) candidates.push(first);
    candidates.sort((a, b) => (b === first) - (a === first) || shown.degrees[b] - shown.degrees[a]);
    const font = cssVar('--font-ui');
    const labels = candidates.map(node => {
        context.font = labelFont(node, font);
        const name = stationOf(node).name;
        const halfWidth = context.measureText(name).width / 2;
        const x = screenX(node);
        const y = screenY(node) + radiusOf(node) + LABEL_GAP_PX;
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
        context.font = labelFont(node, font);
        context.strokeText(name, x, y);
        context.fillText(name, x, y);
    }
}

function labelFont(node, font) {
    return shown.degrees[node] >= HUB_DEGREE || node === shown.centre ? `600 13px ${font}` : `12px ${font}`;
}

function stationOf(node) {
    return network.stations[shown.nodes[node]];
}

/** Better-linked stations are bigger, as in Obsidian's graph. Zooming in past scale 1 lengthens the links but
 * no longer grows the stations, so their names fit between them. */
function radiusOf(node) {
    const radius = NODE_RADIUS + NODE_RADIUS_PER_LINK * Math.sqrt(shown.degrees[node]);
    return Math.max(MIN_NODE_RADIUS_PX, radius * Math.min(1, view.scale));
}

function screenX(node) {
    return positions[2 * node + (view.turned ? 1 : 0)] * view.scale + view.offsetX;
}

function screenY(node) {
    return positions[2 * node + (view.turned ? 0 : 1)] * view.scale + view.offsetY;
}

function canvasPoint(event) {
    const rect = canvas.getBoundingClientRect();
    return { x: event.clientX - rect.left, y: event.clientY - rect.top };
}

function layoutPoint(point) {
    const across = (point.x - view.offsetX) / view.scale;
    const down = (point.y - view.offsetY) / view.scale;
    return view.turned ? { x: down, y: across } : { x: across, y: down };
}

function nodeAt(point) {
    const { x, y } = layoutPoint(point);
    return nearestNode(positions, x, y, HIT_DISTANCE_PX / view.scale);
}

function startPointer(event) {
    if (event.button !== 0 || !shown || positions.length === 0) return;
    canvas.setPointerCapture(event.pointerId);
    press = { node: nodeAt(canvasPoint(event)), x: event.clientX, y: event.clientY, moved: false };
    if (press.node < 0) canvas.classList.add('is-panning');
}

function movePointer(event) {
    if (!shown || positions.length === 0) return;
    if (!press) {
        setHoveredNode(nodeAt(canvasPoint(event)));
        return;
    }
    if (!press.moved && Math.hypot(event.clientX - press.x, event.clientY - press.y) < CLICK_DISTANCE_PX) return;
    press.moved = true;
    followLayout = false;
    if (press.node >= 0) {
        draggedNode = press.node;
        worker.postMessage({ type: 'pin', node: draggedNode, ...layoutPoint(canvasPoint(event)) });
        return;
    }
    view.offsetX += event.clientX - press.x;
    view.offsetY += event.clientY - press.y;
    press.x = event.clientX;
    press.y = event.clientY;
    requestDraw();
}

function endPointer(event) {
    if (!press) return;
    const clicked = event.type === 'pointerup' && !press.moved ? press.node : -1;
    if (draggedNode >= 0) worker.postMessage({ type: 'release' });
    draggedNode = -1;
    press = null;
    canvas.classList.remove('is-panning');
    if (clicked >= 0 && clicked !== shown.centre) showNeighbourhood(shown.nodes[clicked]);
}

function setHoveredNode(node) {
    if (node === hoveredNode) return;
    hoveredNode = node;
    canvas.classList.toggle('is-hovering', node >= 0);
    hoverStatus.textContent = node < 0 ? HOVER_HINT : stationDescription(node);
    requestDraw();
}

function stationDescription(node) {
    const { name, id } = stationOf(node);
    const degree = network.degrees[shown.nodes[node]];
    return `${name} (${id}) · ${degree} linked ${degree === 1 ? 'station' : 'stations'}`;
}

function zoomAtPointer(event) {
    if (!shown) return;
    event.preventDefault();
    followLayout = false;
    const { x, y } = canvasPoint(event);
    view = zoomAt(view, x, y, event.deltaY < 0 ? ZOOM_FACTOR : 1 / ZOOM_FACTOR, MIN_SCALE, MAX_SCALE);
    requestDraw();
}
