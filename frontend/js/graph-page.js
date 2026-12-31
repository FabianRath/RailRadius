// The graph page (#466): a station and its surroundings as a graph of the stations linked by a train without a stop
// between, coloured by country. A click or tap on a station moves to its surroundings.
import { fetchStation, searchStations } from './api.js';
import { boundsOf, fitView, linksByColour, neighbourhood, subgraphEdges, zoomAt } from './network-graph-rules.js';
import { adjacencyOf, degreesOf } from './network-embedding.js';
import { GRAPH_COLOURS, drawPart, nodeAt } from './network-graph-canvas.js';
import {
    addressOfStation, bestLinked, clampLinksAway, countriesShown, countryColours, DEFAULT_LINKS_AWAY, MAX_LINKS_AWAY,
    parseGraph, pinchedView, stationOfAddress,
} from './graph-page-rules.js';
import { stationMatcher } from './station-field-rules.js';
import { initStationField } from './station-field.js';
import { exampleStation, pickExampleStation } from './home-country.js';
import { isUpdatingTimetables } from './server-status.js';
import { stationName } from './station-names.js';
import { fmtNumber, regionName, t } from './i18n.js';
import { escapeHtml } from './util.js';

const WHEEL_ZOOM = 1.2;
const MIN_SCALE = 0.005;
const MAX_SCALE = 20;
// A press that moves less than this is a tap or click, which moves to the station under it
const TAP_DISTANCE_PX = 6;
// A finger hits less exactly than a mouse
const MOUSE_HIT_PX = 8;
const TOUCH_HIT_PX = 22;
// Around the fitted graph, so that no station lies under the buttons in the corner
const FIT_PADDING_PX = 48;

const canvas = document.getElementById('graphCanvas');
const context = canvas.getContext('2d');
const legend = document.getElementById('graphLegend');
const caption = document.getElementById('graphCaption');
const message = document.getElementById('graphMessage');
const footer = document.getElementById('graphFooter');
const count = document.getElementById('graphCount');
const countUnit = document.getElementById('graphCountUnit');
const depthInput = document.getElementById('graphDepth');
const fewerButton = document.getElementById('graphDepthMinus');
const moreButton = document.getElementById('graphDepthPlus');

let network = null;
let colourOf = null;
let field = null;
// The laid-out part on the canvas, as network-graph-canvas draws one, and the station it was laid out around
let shown = null;
let centre = -1;
let linksAway = DEFAULT_LINKS_AWAY;
let worker = null;
let hovered = -1;
let size = { width: 0, height: 0 };
let drawPending = false;
// The pressed pointers' places by id: one pans or taps, two pinch
const pointers = new Map();
let press = null;

/** `graph` is the pending /api/graph, `names` resolves once station names are set, `homeCountry` the visitor's. */
export async function initGraphPage(graph, names, homeCountry) {
    showMessage(t('graph.loading'));
    try {
        const [answer] = await Promise.all([graph, names]);
        network = parseGraph(answer);
    } catch (error) {
        console.error('Graph request failed:', error);
        showMessage(t(await isUpdatingTimetables() ? 'graph.updating' : 'graph.failed'));
        return;
    }
    if (network.stations.length === 0) {
        showMessage(t('graph.empty'));
        return;
    }
    colourOf = countryColours(network, GRAPH_COLOURS.length);
    initControls();
    const wanted = stationOfAddress(location.search);
    const found = wanted === null ? undefined : await linkedStation(wanted);
    const node = found ?? await openingStation(homeCountry);
    // The visitor may have picked one while the example was looked up
    if (centre >= 0) return;
    showAround(node);
    showMessage(wanted !== null && found === undefined ? t('graph.notFound', { name: nameOf(node) }) : '');
}

/** The station of a link's ID, also one its feed has changed since (#424); undefined without links or unknown. */
async function linkedStation(id) {
    if (network.indexOfId.has(id)) return network.indexOfId.get(id);
    try {
        return network.indexOfId.get((await fetchStation(id)).id);
    } catch (error) {
        console.warn('No station for the linked ID:', error);
        return undefined;
    }
}

/** The example station of the visitor's country, as the search picks it, else the best-linked one. */
async function openingStation(homeCountry) {
    try {
        const example = exampleStation(await homeCountry);
        const station = pickExampleStation(await searchStations(example.name), example);
        const node = network.indexOfId.get(station?.id);
        if (node !== undefined) return node;
    } catch (error) {
        console.error('Example station lookup failed:', error);
    }
    return bestLinked(network.degrees);
}

function initControls() {
    const names = network.stations.map(({ id, name }) => [stationName(id, name), name]);
    field = initStationField(
        { input: document.getElementById('graphStation'), results: document.getElementById('graphResults') },
        {
            matches: stationMatcher(names, network.degrees),
            describe: node => ({
                name: nameOf(node),
                country: network.stations[node].country,
                detail: t('graph.linked', { count: network.degrees[node] }),
            }),
            pick: moveTo,
        });
    depthInput.max = MAX_LINKS_AWAY;
    depthInput.value = linksAway;
    fewerButton.addEventListener('click', () => setLinksAway(linksAway - 1));
    moreButton.addEventListener('click', () => setLinksAway(linksAway + 1));
    depthInput.addEventListener('change', () => setLinksAway(depthInput.value));
    enableSteps();
    canvas.addEventListener('pointerdown', startPointer);
    canvas.addEventListener('pointermove', movePointer);
    canvas.addEventListener('pointerup', endPointer);
    canvas.addEventListener('pointercancel', endPointer);
    canvas.addEventListener('pointerleave', () => hover(-1));
    canvas.addEventListener('wheel', zoomAtPointer, { passive: false });
    new ResizeObserver(resizeCanvas).observe(canvas);
    new MutationObserver(requestDraw).observe(document.documentElement, { attributeFilter: ['data-theme'] });
}

function nameOf(node) {
    const { id, name } = network.stations[node];
    return stationName(id, name);
}

function setLinksAway(value) {
    linksAway = clampLinksAway(value);
    depthInput.value = linksAway;
    enableSteps();
    if (centre >= 0) showAround(centre);
}

function enableSteps() {
    fewerButton.disabled = linksAway <= 1;
    moreButton.disabled = linksAway >= MAX_LINKS_AWAY;
}

/** The visitor's own move, which the address follows, so the view can be shared. */
function moveTo(node) {
    history.replaceState(null, '', addressOfStation(location.pathname, network.stations[node].id));
    showMessage('');
    showAround(node);
}

/** Lays out the station's surroundings in a worker; the graph shown before stays until it has. */
function showAround(node) {
    centre = node;
    field.show(nameOf(node));
    document.getElementById('graphCountry').textContent = network.stations[node].country ?? '';
    const { nodes } = neighbourhood(network.adjacency, node, linksAway);
    const edges = subgraphEdges(network.edges, network.stations.length, nodes);
    worker?.terminate();
    worker = new Worker(new URL('./network-layout-worker.js', import.meta.url), { type: 'module' });
    worker.onmessage = ({ data }) => {
        if (!data.positions) return;
        worker.terminate();
        show(partOf(nodes, edges, data.positions));
    };
    worker.onerror = event => {
        console.error('Graph layout failed:', event.message);
        showMessage(t('graph.failed'));
    };
    worker.postMessage({ nodeCount: nodes.length, edges, startAlpha: 1 });
}

/** A part as network-graph-canvas draws it; the station it is around comes first among its nodes. */
function partOf(nodes, edges, positions) {
    const degrees = degreesOf(nodes.length, edges);
    const colours = Uint8Array.from(nodes,
        node => colourOf.get(network.stations[node].country) ?? GRAPH_COLOURS.length);
    return {
        nodes, edges, positions, degrees, colours, centre: 0, view: null,
        adjacency: adjacencyOf(degrees, edges),
        linkGroups: linksByColour(edges, colours, GRAPH_COLOURS.length),
        // Without hover, names are how a station is told apart: at every zoom where they fit
        labelMinScale: 0,
    };
}

function show(part) {
    shown = part;
    press = null;
    hovered = -1;
    count.textContent = fmtNumber(part.nodes.length);
    countUnit.textContent = t('board.stations', { count: part.nodes.length });
    showLegend(part);
    showCaption(0);
    // After the legend and caption, whose height the view leaves free
    if (size.width > 0) part.view = fitted(part);
    requestDraw();
}

/** The whole part in the canvas above the footer. */
function fitted(part) {
    return fitView(boundsOf(part.positions), size.width, size.height - footer.offsetHeight, FIT_PADDING_PX);
}

function showLegend(part) {
    legend.innerHTML = countriesShown(network.stations, part.nodes, colourOf, GRAPH_COLOURS.length)
        .map(({ country, count: stations, colour }) => '<li>'
            + `<span class="graph-swatch graph-swatch-${colour}"></span>`
            + `<span>${escapeHtml(country ? regionName(country) : t('graph.unknownCountry'))}</span>`
            + `<span class="legend-count">${fmtNumber(stations)}</span></li>`)
        .join('');
}

/** Names a station of the shown part and how many stations it is linked to, in the whole network. */
function showCaption(partNode) {
    const node = shown.nodes[partNode];
    const { country } = network.stations[node];
    caption.innerHTML = `<strong>${escapeHtml(nameOf(node))}</strong> `
        + `${escapeHtml([country && regionName(country), t('graph.linked', { count: network.degrees[node] })]
            .filter(Boolean).join(' · '))}`;
}

function showMessage(text) {
    message.textContent = text;
    message.hidden = !text;
}

function resizeCanvas() {
    const { width, height } = canvas.getBoundingClientRect();
    if (width === 0 || height === 0) return;
    const pixelRatio = window.devicePixelRatio || 1;
    canvas.width = Math.round(width * pixelRatio);
    canvas.height = Math.round(height * pixelRatio);
    context.setTransform(pixelRatio, 0, 0, pixelRatio, 0, 0);
    const before = size;
    size = { width, height };
    if (shown?.view) {
        // Keeps the centre of what was in view in the centre, at the visitor's zoom
        shown.view.offsetX += (width - before.width) / 2;
        shown.view.offsetY += (height - before.height) / 2;
    } else if (shown) {
        shown.view = fitted(shown);
    }
    requestDraw();
}

function requestDraw() {
    if (drawPending) return;
    drawPending = true;
    requestAnimationFrame(() => {
        drawPending = false;
        context.clearRect(0, 0, size.width, size.height);
        if (shown?.view) drawPart(context, size, shown, hovered, partNode => nameOf(shown.nodes[partNode]));
    });
}

function canvasPoint(event) {
    const { left, top } = canvas.getBoundingClientRect();
    return { x: event.clientX - left, y: event.clientY - top };
}

function stationAt(event) {
    return nodeAt(shown, canvasPoint(event), event.pointerType === 'touch' ? TOUCH_HIT_PX : MOUSE_HIT_PX);
}

function startPointer(event) {
    if (event.button !== 0 || !shown?.view) return;
    canvas.setPointerCapture(event.pointerId);
    const point = canvasPoint(event);
    pointers.set(event.pointerId, point);
    // A second finger makes it a pinch: neither finger taps then
    press = pointers.size === 1 ? { node: stationAt(event), start: point, moved: false } : null;
}

function movePointer(event) {
    if (!shown?.view) return;
    if (!pointers.has(event.pointerId)) {
        if (event.pointerType === 'mouse') hover(stationAt(event));
        return;
    }
    const point = canvasPoint(event);
    if (press && !press.moved
        && Math.hypot(point.x - press.start.x, point.y - press.start.y) < TAP_DISTANCE_PX) return;
    if (press) press.moved = true;
    canvas.classList.add('is-panning');
    const before = [...pointers.values()].slice(0, 2);
    const previous = pointers.get(event.pointerId);
    pointers.set(event.pointerId, point);
    if (before.length === 2) {
        const after = [...pointers.values()].slice(0, 2);
        shown.view = pinchedView(shown.view, before, after, MIN_SCALE, MAX_SCALE);
    } else {
        shown.view.offsetX += point.x - previous.x;
        shown.view.offsetY += point.y - previous.y;
    }
    requestDraw();
}

function endPointer(event) {
    pointers.delete(event.pointerId);
    if (pointers.size === 0) canvas.classList.remove('is-panning');
    const tapped = event.type === 'pointerup' && press && !press.moved ? press.node : -1;
    press = null;
    // The first node is the station shown already
    if (tapped > 0) moveTo(shown.nodes[tapped]);
}

function hover(partNode) {
    if (partNode === hovered || !shown) return;
    hovered = partNode;
    canvas.classList.toggle('is-hovering', partNode >= 0);
    showCaption(Math.max(0, partNode));
    requestDraw();
}

function zoomAtPointer(event) {
    if (!shown?.view) return;
    event.preventDefault();
    const { x, y } = canvasPoint(event);
    shown.view = zoomAt(shown.view, x, y, event.deltaY < 0 ? WHEEL_ZOOM : 1 / WHEEL_ZOOM, MIN_SCALE, MAX_SCALE);
    requestDraw();
}
