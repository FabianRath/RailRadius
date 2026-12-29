import { fetchAdminNetworkGraph } from './api.js';
import { icon } from './icons.js';
import { adjacencyOf, degreesOf } from './network-embedding.js';
import {
    anchoredView, boundsOf, feedColours, findStations, fitView, linksByColour, neighbourhood, sourceOf, subgraphEdges,
    zoomAt,
} from './network-graph-rules.js';
import { FEED_COLOURS, drawPart, drawProgress, nodeAt, screenX, screenY } from './network-graph-canvas.js';
import { normalized } from './result-list-rules.js';
import { escapeHtml } from './util.js';

const NEIGHBOURHOOD_START_ALPHA = 1;
const WHOLE_NETWORK_START_ALPHA = 0.05;
// A neighbourhood with more stations than this is laid out as gently as the whole network: hot forces would take long
// (~8 s at this size) and tangle it.
const LARGE_PART_STATIONS = 15000;
const STATION_SUGGESTIONS = 20;
const ZOOM_FACTOR = 1.2;
const MIN_SCALE = 0.005;
const MAX_SCALE = 20;
// Fitting a few stations stops at this scale instead of spreading them over the whole canvas.
const MAX_FIT_SCALE = 4;
const FIT_PADDING_PX = 40;
// A press that moves less than this is a click, which shows the station's neighbourhood.
const CLICK_DISTANCE_PX = 4;
const HOVER_HINT = 'Hover over a station for details.';
// The admin panel stays English, whatever the page's language
const COUNTRY_NAMES = new Intl.DisplayNames(['en'], { type: 'region' });

const canvas = document.getElementById('networkGraphCanvas');
const context = canvas.getContext('2d');
const status = document.getElementById('networkGraphStatus');
const hoverStatus = document.getElementById('networkGraphHover');
const form = document.getElementById('networkGraphForm');
const search = form.querySelector('.network-graph-search');
const stationInput = document.getElementById('networkGraphStation');
const results = document.getElementById('networkGraphResults');
const clearButton = document.getElementById('networkGraphClear');
const depthInput = document.getElementById('networkGraphDepth');
const refreshButton = document.getElementById('networkGraphRefresh');
const legend = document.getElementById('networkGraphLegend');
const graphView = document.getElementById('networkGraphView');
const fullscreenButton = document.getElementById('networkGraphFullscreen');

// The loaded network. A shown part of it (`shown`) lists its stations in `nodes`, by their index in the network, and
// carries its own layout: positions, worker, view. The whole network's part stays laid out while a neighbourhood is
// shown, so going back is instant. A part is shown only once its layout has settled (`laying` until then).
let network = null;
let whole = null;
let shown = null;
let laying = null;
let centreStation = -1;
let legendOpen = false;
let press = null;
let hoveredNode = -1;
let drawPending = false;
let canvasSize = { width: 0, height: 0 };

export function initNetworkGraph() {
    refreshButton.addEventListener('click', refreshNetworkGraph);
    form.addEventListener('submit', event => {
        event.preventDefault();
        showTypedStation();
    });
    initStationSearch();
    clearButton.addEventListener('click', showWholeNetwork);
    document.getElementById('networkGraphWhole').addEventListener('click', showWholeNetwork);
    document.getElementById('networkGraphFit').addEventListener('click', () => {
        if (!shown) return;
        shown.view = fittedView(shown.positions);
        requestDraw();
    });
    fullscreenButton.addEventListener('click', toggleFullscreen);
    document.addEventListener('fullscreenchange', () => {
        fullscreenButton.textContent = document.fullscreenElement === graphView ? 'Exit fullscreen' : 'Fullscreen';
    });
    legend.addEventListener('click', event => {
        if (!event.target.closest('.legend-others')) return;
        legendOpen = !legendOpen;
        showLegend();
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
    const centreId = centreStation >= 0 ? network.stations[centreStation].id : null;
    for (const part of new Set([whole, shown, laying])) part?.worker.terminate();
    network = null;
    whole = null;
    laying = null;
    show(null);
    try {
        loadNetwork(await fetchAdminNetworkGraph());
        const kept = network.stations.findIndex(station => station.id === centreId);
        if (kept >= 0) showNeighbourhood(kept);
        else showWholeNetwork();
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

/** The station field works like the page's own search: results under it, picked with a click or Enter. */
function initStationSearch() {
    stationInput.addEventListener('input', showResults);
    stationInput.addEventListener('focus', () => {
        stationInput.select();
        stationInput.addEventListener('mouseup', event => event.preventDefault(), { once: true });
    });
    // Escape closes the results only, not the admin panel around them
    stationInput.addEventListener('keydown', event => {
        if (event.key !== 'Escape' || results.childElementCount === 0) return;
        event.preventDefault();
        event.stopPropagation();
        results.replaceChildren();
    });
    results.addEventListener('click', event => {
        const item = event.target.closest('.station-item');
        if (!item) return;
        results.replaceChildren();
        showNeighbourhood(Number(item.dataset.node));
    });
    document.addEventListener('click', event => {
        if (!search.contains(event.target)) results.replaceChildren();
    });
}

function showResults() {
    if (!network) return;
    if (!stationInput.value.trim()) {
        results.replaceChildren();
        return;
    }
    const nodes = findStations(network.foldedNames, network.degrees, stationInput.value, STATION_SUGGESTIONS);
    results.innerHTML = nodes.length === 0 ? '<div class="no-results">No station matches</div>'
        : `<div class="station-list">${nodes.map(stationItemHtml).join('')}</div>`;
}

function stationItemHtml(node) {
    const { name, id } = network.stations[node];
    const degree = network.degrees[node];
    return `<div class="station-item" data-node="${node}">`
        + `<div class="station-name">${escapeHtml(name)}`
        + ` <span class="country-badge">${escapeHtml(sourceOf(id))}</span></div>`
        + `<div class="station-id">${degree} linked ${degree === 1 ? 'station' : 'stations'} · ${escapeHtml(id)}</div>`
        + '</div>';
}

/** Enter or Show: the typed station's neighbourhood, or the shown one's again with the new number of links away. */
function showTypedStation() {
    if (!network) return;
    results.replaceChildren();
    const typed = stationInput.value.trim();
    if (!typed) {
        showWholeNetwork();
        return;
    }
    const keepCentre = centreStation >= 0 && typed === network.stations[centreStation].name;
    const node = keepCentre ? centreStation : findStations(network.foldedNames, network.degrees, typed, 1)[0];
    if (node === undefined) {
        status.textContent = `No station matches “${typed}”.`;
        return;
    }
    showNeighbourhood(node);
}

/** `anchor` ({ x, y, scale }), for a station clicked on the canvas, keeps it where it was at that zoom. */
function showNeighbourhood(centre, anchor = null) {
    const depth = Math.min(Number(depthInput.max), Math.max(1, Math.round(Number(depthInput.value)) || 1));
    depthInput.value = depth;
    centreStation = centre;
    stationInput.value = network.stations[centre].name;
    clearButton.hidden = false;
    const reached = neighbourhood(network.adjacency, centre, depth);
    const others = reached.nodes.length - 1;
    const allReached = reached.depth < depth ? ', no station lies further out' : '';
    display(layOut({
        nodes: reached.nodes,
        edges: subgraphEdges(network.edges, network.stations.length, reached.nodes),
        centre: 0,
        title: `${network.stations[centre].name} and the ${others.toLocaleString()} `
            + `${others === 1 ? 'station' : 'stations'} up to ${reached.depth} `
            + `${reached.depth === 1 ? 'link' : 'links'} away${allReached}`,
    }, reached.nodes.length > LARGE_PART_STATIONS ? WHOLE_NETWORK_START_ALPHA : NEIGHBOURHOOD_START_ALPHA), anchor);
}

function showWholeNetwork() {
    if (!network) return;
    centreStation = -1;
    stationInput.value = '';
    clearButton.hidden = true;
    results.replaceChildren();
    whole ??= layOut({
        nodes: Array.from(network.stations, (_, node) => node),
        edges: network.edges,
        centre: -1,
        title: `Whole network: ${network.stations.length.toLocaleString()} stations`,
    }, WHOLE_NETWORK_START_ALPHA);
    display(whole, null);
}

/** Shows `part` once its layout has settled; until then the graph shown before stays and the status counts up. */
function display(part, anchor) {
    if (laying && laying !== whole && laying !== part) laying.worker.terminate();
    laying = null;
    part.anchor = anchor;
    if (part.positions.length > 0) {
        show(part);
        return;
    }
    laying = part;
    showProgress();
}

/** Adds to `part` what drawing it needs and starts laying it out in a worker of its own. */
function layOut(part, startAlpha) {
    part.degrees = degreesOf(part.nodes.length, part.edges);
    part.adjacency = adjacencyOf(part.degrees, part.edges);
    Object.assign(part, feedColours(part.nodes.map(node => network.stations[node].id), FEED_COLOURS.length));
    part.linkGroups = linksByColour(part.edges, part.colours, FEED_COLOURS.length);
    part.positions = new Float32Array(0);
    part.progress = 0;
    part.view = null;
    part.worker = new Worker(new URL('./network-layout-worker.js', import.meta.url), { type: 'module' });
    part.worker.onmessage = ({ data }) => {
        if (!data.positions) {
            part.progress = data.progress;
            if (part === laying) showProgress();
            return;
        }
        part.positions = data.positions;
        if (part !== laying) return;
        laying = null;
        show(part);
    };
    part.worker.onerror = event => {
        status.textContent = `Network layout failed: ${event.message}`;
    };
    part.worker.postMessage({ nodeCount: part.nodes.length, edges: part.edges, startAlpha });
    return part;
}

/** Puts a laid-out part on the canvas, or clears it for null. */
function show(part) {
    if (shown && shown !== whole && shown !== part) shown.worker.terminate();
    shown = part;
    press = null;
    hoveredNode = -1;
    hoverStatus.textContent = HOVER_HINT;
    legendOpen = false;
    showLegend();
    if (part) {
        part.view ??= startView(part);
        showGraphStatus();
    }
    requestDraw();
}

/** The whole part in view, or for a clicked station that station where it was, at that zoom or closer in. */
function startView(part) {
    const fitted = fittedView(part.positions);
    if (!part.anchor) return fitted;
    const { x, y, scale } = part.anchor;
    const centre = { x: part.positions[2 * part.centre], y: part.positions[2 * part.centre + 1] };
    return anchoredView(fitted, scale, centre, { x, y });
}

function fittedView(positions) {
    const fitted = fitView(boundsOf(positions), canvasSize.width, canvasSize.height, FIT_PADDING_PX);
    return fitted.scale <= MAX_FIT_SCALE ? fitted
        : zoomAt(fitted, canvasSize.width / 2, canvasSize.height / 2, MAX_FIT_SCALE / fitted.scale, 0, Infinity);
}

function showProgress() {
    status.textContent = `${laying.title} · laying out… ${Math.round(100 * laying.progress)} %`;
    // A shown graph stays as it is: only the empty canvas counts along
    if (!shown) requestDraw();
}

function showLegend() {
    legend.innerHTML = (shown?.legend ?? []).map(({ source, count, colour, others }) => {
        const countHtml = `<span class="legend-count">${count.toLocaleString()}</span>`;
        const swatch = `<span class="graph-swatch graph-swatch-${colour}"></span>`;
        if (!others) return `<li>${swatch}${escapeHtml(source)}${countHtml}</li>`;
        const row = `<li class="legend-others${legendOpen ? ' is-open' : ''}" title="${legendOpen ? 'Hide' : 'Show'} `
            + `these feeds">${swatch}${others.length} other ${others.length === 1 ? 'feed' : 'feeds'}`
            + `${icon('chevron-right')}${countHtml}</li>`;
        if (!legendOpen) return row;
        return row + others.map(feed => `<li class="legend-other-feed">${escapeHtml(feed.source)}`
            + `<span class="legend-count">${feed.count.toLocaleString()}</span></li>`).join('');
    }).join('');
}

function showGraphStatus() {
    status.textContent = `${shown.title} · ${(shown.edges.length / 2).toLocaleString()} links`;
}

function resizeCanvas() {
    const { width, height } = canvas.getBoundingClientRect();
    if (width === 0 || height === 0) return;
    const pixelRatio = window.devicePixelRatio || 1;
    canvas.width = Math.round(width * pixelRatio);
    canvas.height = Math.round(height * pixelRatio);
    context.setTransform(pixelRatio, 0, 0, pixelRatio, 0, 0);
    // Keeps the centre of what was in view in the centre
    for (const part of new Set([shown, whole])) {
        if (!part?.view) continue;
        part.view.offsetX += (width - canvasSize.width) / 2;
        part.view.offsetY += (height - canvasSize.height) / 2;
    }
    canvasSize = { width, height };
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
    if (shown) drawPart(context, canvasSize, shown, hoveredNode, node => stationOf(node).name);
    else if (laying) drawProgress(context, canvasSize, laying);
}

function stationOf(node) {
    return network.stations[shown.nodes[node]];
}

function canvasPoint(event) {
    const rect = canvas.getBoundingClientRect();
    return { x: event.clientX - rect.left, y: event.clientY - rect.top };
}

function startPointer(event) {
    if (event.button !== 0 || !shown) return;
    canvas.setPointerCapture(event.pointerId);
    press = { node: nodeAt(shown, canvasPoint(event)), x: event.clientX, y: event.clientY, moved: false };
}

/** A press drags the view, wherever it starts; one that hardly moves is a click on the station under it. */
function movePointer(event) {
    if (!shown) return;
    if (!press) {
        setHoveredNode(nodeAt(shown, canvasPoint(event)));
        return;
    }
    if (!press.moved && Math.hypot(event.clientX - press.x, event.clientY - press.y) < CLICK_DISTANCE_PX) return;
    press.moved = true;
    canvas.classList.add('is-panning');
    shown.view.offsetX += event.clientX - press.x;
    shown.view.offsetY += event.clientY - press.y;
    press.x = event.clientX;
    press.y = event.clientY;
    requestDraw();
}

function endPointer(event) {
    if (!press) return;
    const clicked = event.type === 'pointerup' && !press.moved ? press.node : -1;
    press = null;
    canvas.classList.remove('is-panning');
    if (clicked < 0 || clicked === shown.centre) return;
    const anchor = { x: screenX(shown, clicked), y: screenY(shown, clicked), scale: shown.view.scale };
    showNeighbourhood(shown.nodes[clicked], anchor);
}

function setHoveredNode(node) {
    if (node === hoveredNode) return;
    hoveredNode = node;
    canvas.classList.toggle('is-hovering', node >= 0);
    if (node < 0) hoverStatus.textContent = HOVER_HINT;
    else hoverStatus.innerHTML = stationDescriptionHtml(node);
    requestDraw();
}

/** The station's name, then its country, feed, links and ID. */
function stationDescriptionHtml(node) {
    const { name, id, country } = stationOf(node);
    const degree = network.degrees[shown.nodes[node]];
    const details = [country ? COUNTRY_NAMES.of(country) : 'country unknown', `${sourceOf(id)} feed`,
        `${degree} linked ${degree === 1 ? 'station' : 'stations'}`, id];
    if (node !== shown.centre) details.push('click for its neighbourhood');
    return `<strong>${escapeHtml(name)}</strong><br>${details.map(escapeHtml).join(' · ')}`;
}

function zoomAtPointer(event) {
    if (!shown) return;
    event.preventDefault();
    const { x, y } = canvasPoint(event);
    shown.view = zoomAt(shown.view, x, y, event.deltaY < 0 ? ZOOM_FACTOR : 1 / ZOOM_FACTOR, MIN_SCALE, MAX_SCALE);
    requestDraw();
}
