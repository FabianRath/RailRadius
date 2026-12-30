// PROTOTYPE: the graph as a page of its own. The whole network arrives laid out (build.mjs); only a neighbourhood is
// laid out here. Coloured by country instead of by timetable feed, which means nothing to a visitor.
import { adjacencyOf, degreesOf } from '../js/network-embedding.js';
import {
    anchoredView, feedColours, fittedView, linksByColour, neighbourhood, subgraphEdges, zoomAt,
} from '../js/network-graph-rules.js';
import { FEED_COLOURS, drawPart, nodeAt, screenX, screenY } from '../js/network-graph-canvas.js';
import { fmtNumber, regionName } from '../js/i18n.js';
import { escapeHtml } from '../js/util.js';
import { say } from './texts.js';

const CLICK_DISTANCE_PX = 6;
const WHEEL_ZOOM = 1.2;
const MIN_SCALE = 0.005;
const MAX_SCALE = 20;
const MORPH_MS = 1100;

let canvas, context, legend, caption, onShown;
let network = null;
let loading = null;
let whole = null;
let shown = null;
let hovered = -1;
let depth = 3;
let size = { width: 0, height: 0 };
let drawPending = false;
let layoutWorker = null;
// Pressed pointers by id, two of them pinch
const pointers = new Map();
let press = null;

export function prefetchGraph() {
    loading ??= load();
    return loading;
}

async function load() {
    const { stations, links } = await (await fetch(new URL('./data/graph.json', import.meta.url))).json();
    const edges = Int32Array.from(links);
    const degrees = degreesOf(stations.length, edges);
    network = {
        stations: stations.map(([id, name, country, , , longitude, latitude]) =>
            ({ id, name, country, longitude, latitude })),
        edges, degrees, adjacency: adjacencyOf(degrees, edges),
    };
    const nodes = Array.from(stations, (_, node) => node);
    whole = partOf(nodes, edges, -1, Float32Array.from(stations.flatMap(([, , , x, y]) => [x, y])));
    return network;
}

/** Draws into the stage's canvas; shownChanged(station or null, stations shown) after each change of what is shown. */
export function initGraph(stage, shownChanged) {
    canvas = stage.querySelector('canvas');
    context = canvas.getContext('2d');
    legend = stage.querySelector('.pp-legend');
    caption = stage.querySelector('.pp-caption');
    onShown = shownChanged;
    canvas.addEventListener('pointerdown', onPress);
    canvas.addEventListener('pointermove', onMove);
    canvas.addEventListener('pointerup', onRelease);
    canvas.addEventListener('pointercancel', onRelease);
    canvas.addEventListener('pointerleave', () => hover(-1));
    canvas.addEventListener('wheel', event => {
        event.preventDefault();
        zoom(pointOf(event), event.deltaY < 0 ? WHEEL_ZOOM : 1 / WHEEL_ZOOM);
    }, { passive: false });
    new ResizeObserver(resize).observe(canvas);
    new MutationObserver(requestDraw).observe(document.documentElement, { attributeFilter: ['data-theme'] });
}

/** Opens at the station's neighbourhood if one is given, else as it was left, at first on the whole network. */
export async function openGraph(stationId = null) {
    await prefetchGraph();
    const node = stationId === null ? -1 : nodeOf(stationId);
    if (node >= 0) showStation(node);
    else if (!shown) showWhole();
    performance.mark('graph-drawn');
}

export function showWhole() {
    layoutWorker?.terminate();
    show(whole);
}

export function setDepth(links) {
    depth = links;
    if (shown && shown.centre >= 0) showStation(shown.nodes[shown.centre]);
}

export const nodeOf = stationId => network.stations.findIndex(station => station.id === stationId);

/** Lays out the station's neighbourhood; `anchor` keeps a clicked station where it was. */
export function showStation(node, anchor = null) {
    const { nodes } = neighbourhood(network.adjacency, node, depth);
    const edges = subgraphEdges(network.edges, network.stations.length, nodes);
    layoutWorker?.terminate();
    layoutWorker = new Worker(new URL('../js/network-layout-worker.js', import.meta.url), { type: 'module' });
    layoutWorker.onmessage = ({ data }) => {
        if (!data.positions) return;
        layoutWorker.terminate();
        const part = partOf(nodes, edges, 0, data.positions);
        if (anchor) {
            const centre = { x: data.positions[0], y: data.positions[1] };
            part.view = anchoredView(fittedView(data.positions, size), anchor.scale, centre, anchor);
        }
        show(part);
    };
    layoutWorker.postMessage({ nodeCount: nodes.length, edges, startAlpha: 1 });
}

function partOf(nodes, edges, centre, positions) {
    const degrees = degreesOf(nodes.length, edges);
    const { colours, legend: entries } = feedColours(nodes.map(node => `${network.stations[node].country ?? '?'}:`),
        FEED_COLOURS.length);
    return { nodes, edges, centre, positions, degrees, colours, entries, adjacency: adjacencyOf(degrees, edges),
        linkGroups: linksByColour(edges, colours, FEED_COLOURS.length), view: null };
}

function show(part) {
    shown = part;
    hovered = -1;
    if (size.width) part.view ??= fittedView(part.positions, size);
    legend.innerHTML = part.entries.map(({ source, count, colour }) =>
        `<li><span class="graph-swatch graph-swatch-${colour}"></span>`
        + `${escapeHtml(source ? regionName(source) : say('others'))}`
        + `<span class="legend-count">${fmtNumber(count)}</span></li>`).join('');
    onShown(part.centre < 0 ? null : network.stations[part.nodes[part.centre]], part.nodes.length);
    requestDraw();
}

/**
 * Moves the stations from their places on a map to their places in the graph, or back. placeOf(station) gives a
 * station's pixel on that map, which must cover the same part of the screen as the canvas.
 */
export async function morph(placeOf, back = false) {
    resize();
    show(whole);
    whole.view = fittedView(whole.positions, size);
    const { view, positions: graph } = whole;
    const onMap = new Float32Array(graph.length);
    network.stations.forEach((station, node) => {
        const { x, y } = placeOf(station);
        onMap[2 * node + (view.turned ? 1 : 0)] = (x - view.offsetX) / view.scale;
        onMap[2 * node + (view.turned ? 0 : 1)] = (y - view.offsetY) / view.scale;
    });
    const part = { ...whole, positions: new Float32Array(graph.length) };
    shown = part;
    const started = performance.now();
    for (let share = 0; share < 1;) {
        share = Math.min(1, (performance.now() - started) / MORPH_MS);
        const eased = share < 0.5 ? 4 * share ** 3 : 1 - (2 - 2 * share) ** 3 / 2;
        const toGraph = back ? 1 - eased : eased;
        for (let i = 0; i < graph.length; i++) part.positions[i] = onMap[i] + (graph[i] - onMap[i]) * toGraph;
        draw();
        await new Promise(requestAnimationFrame);
    }
    shown = whole;
    if (!back) requestDraw();
}

function resize() {
    const { width, height } = canvas.getBoundingClientRect();
    if (width === 0 || height === 0 || (width === size.width && height === size.height)) return;
    canvas.width = Math.round(width * devicePixelRatio);
    canvas.height = Math.round(height * devicePixelRatio);
    context.setTransform(devicePixelRatio, 0, 0, devicePixelRatio, 0, 0);
    size = { width, height };
    if (whole) whole.view = fittedView(whole.positions, size);
    if (shown && shown !== whole) shown.view = fittedView(shown.positions, size);
    draw();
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
    context.clearRect(0, 0, size.width, size.height);
    if (shown?.view) drawPart(context, size, shown, hovered, node => network.stations[shown.nodes[node]].name);
}

function pointOf(event) {
    const { left, top } = canvas.getBoundingClientRect();
    return { x: event.clientX - left, y: event.clientY - top };
}

function zoom({ x, y }, factor) {
    if (!shown) return;
    shown.view = zoomAt(shown.view, x, y, factor, MIN_SCALE, MAX_SCALE);
    requestDraw();
}

function onPress(event) {
    if (!shown) return;
    canvas.setPointerCapture(event.pointerId);
    pointers.set(event.pointerId, pointOf(event));
    press = pointers.size === 1 ? { node: nodeAt(shown, pointOf(event)), start: pointOf(event), moved: false } : null;
}

function onMove(event) {
    if (!shown) return;
    const now = pointOf(event);
    const before = pointers.get(event.pointerId);
    if (!before) {
        hover(nodeAt(shown, now));
        return;
    }
    if (press && !press.moved && Math.hypot(now.x - press.start.x, now.y - press.start.y) < CLICK_DISTANCE_PX) return;
    if (press) press.moved = true;
    const other = [...pointers].find(([id]) => id !== event.pointerId)?.[1];
    if (other) {
        const spread = point => Math.hypot(point.x - other.x, point.y - other.y);
        zoom({ x: (now.x + other.x) / 2, y: (now.y + other.y) / 2 }, spread(now) / Math.max(1, spread(before)));
    } else {
        shown.view.offsetX += now.x - before.x;
        shown.view.offsetY += now.y - before.y;
        requestDraw();
    }
    pointers.set(event.pointerId, now);
}

function onRelease(event) {
    pointers.delete(event.pointerId);
    const clicked = event.type === 'pointerup' && press && !press.moved ? press.node : -1;
    press = null;
    if (clicked < 0 || clicked === shown.centre) return;
    const anchor = { x: screenX(shown, clicked), y: screenY(shown, clicked), scale: shown.view.scale };
    showStation(shown.nodes[clicked], anchor);
}

function hover(node) {
    if (node === hovered || !shown) return;
    hovered = node;
    canvas.classList.toggle('is-hovering', node >= 0);
    const index = shown.nodes[node];
    caption.textContent = node < 0 ? '' : `${network.stations[index].name}: ${say('linked')(network.degrees[index])}`;
    requestDraw();
}
