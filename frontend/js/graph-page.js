// The graph page (#466): a station and its surroundings as a graph of the stations linked by a train without a stop
// between, coloured by country. A click or tap on a station moves to its surroundings.
import { fetchStation, hasAdminToken } from './api.js';
import {
    boundsOf, feedColours, fitView, linksByColour, neighbourhood, subgraphEdges,
} from './network-graph-rules.js';
import { adjacencyOf, degreesOf } from './network-embedding.js';
import { GRAPH_COLOURS, drawNames, drawPart, placeNames, readInk } from './network-graph-canvas.js';
import {
    asksForWhole, clampLinksAway, countryColours, DEFAULT_LINKS_AWAY, MAX_LINKS_AWAY,
    linkedIndex, openingStation, parseGraph, queryOfStation, stationOfAddress, WHOLE_QUERY,
} from './graph-page-rules.js';
import { initGraphGestures } from './graph-gestures.js';
import { createPainter } from './graph-painter.js';
import { showLegend } from './graph-legend.js';
import { initWholeButton, wholePositions } from './graph-whole.js';
import { stationMatcher } from './station-field-rules.js';
import { initStationField } from './station-field.js';
import { isUpdatingTimetables } from './server-status.js';
import { stationName } from './station-names.js';
import { fmtNumber, regionName, t } from './i18n.js';
import { escapeHtml } from './util.js';
import { pageAddress, setPageQuery } from './page-address.js';
import { queryOf } from './pages.js';
import { carry } from './station-carry.js';

// Around the fitted graph, so that no station lies under the buttons in the corner
const FIT_PADDING_PX = 48;

const canvas = document.getElementById('graphCanvas');
const context = canvas.getContext('2d');
const caption = document.getElementById('graphCaption');
const message = document.getElementById('graphMessage');
const footer = document.getElementById('graphFooter');
const count = document.getElementById('graphCount');
const countUnit = document.getElementById('graphCountUnit');
const depthInput = document.getElementById('graphDepth');
const fewerButton = document.getElementById('graphDepthMinus');
const moreButton = document.getElementById('graphDepthPlus');
const feedsBox = document.getElementById('graphFeedsBox');
const feedsButton = document.getElementById('graphFeeds');

let network = null;
// The station that came along while the graph was loading
let arrived = null;
// The admin's colouring by timetable feed instead of by country
let byFeed = false;
let colourOf = null;
let field = null;
// The laid-out part on the canvas, as network-graph-canvas draws one, and the station last laid out around, which
// stays while the whole network is shown
let shown = null;
let centre = -1;
// Counts the views asked for, so that the whole network's late positions don't replace a newer one
let asked = 0;
let linksAway = DEFAULT_LINKS_AWAY;
let worker = null;
let hovered = -1;
let size = { width: 0, height: 0 };
const painter = createPainter(canvas, context, {
    draw: () => {
        drawPart(context, size, colouredPart(), hovered);
        placedNames()();
    },
    view: () => shown?.view ?? null,
    size: () => size,
    hovered: () => hovered,
    whole: () => shown?.centre < 0 ? shown : null,
    colouredPart,
    names: placedNames,
});

/** The shown part in the theme's colours, as network-graph-canvas draws it. */
function colouredPart() {
    return { ...shown, ink: readInk() };
}

/** Places the shown part's names and answers a function that draws them at its view of that moment. */
function placedNames() {
    const hoveredNode = hovered;
    const part = colouredPart();
    const names = placeNames(context, size, part, hoveredNode, partNode => nameOf(part.nodes[partNode]));
    // The view moves in place or is replaced, the colours stay until the next restyle
    return () => drawNames(context, { ...part, view: shown.view }, hoveredNode, names);
}

/**
 * `graph` is the pending /api/graph, `names` resolves once station names are set, `homeCountry` the visitor's and
 * `stationId` that of a station which came along from another page, if one did.
 */
export async function initGraphPage(graph, names, homeCountry, stationId = null) {
    arrived = stationId;
    feedsButton.addEventListener('click', toggleFeeds);
    // The dev login may have come before the page
    setAdmin(hasAdminToken());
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
    await open(homeCountry);
    await initWholeButton(showWhole);
}

/** Offers the colours by timetable feed while logged in as dev; a logout goes back to the countries'. */
export function setAdmin(loggedIn) {
    feedsBox.hidden = !loggedIn;
    if (!loggedIn && byFeed) toggleFeeds();
}

/** Recolours the shown graph where it is: the same stations, positions and view. */
function toggleFeeds() {
    byFeed = !byFeed;
    feedsButton.setAttribute('aria-pressed', String(byFeed));
    feedsButton.classList.toggle('is-active', byFeed);
    if (!shown) return;
    const { view } = shown;
    show(partOf(shown.nodes, shown.edges, shown.positions, shown.centre));
    shown.view = view;
}

/** A station that came along from another page (#467); the page stays as it is if no train links it. */
export function showGraphStation(stationId) {
    // Still loading: the page opens at it then
    if (centre < 0) {
        arrived = stationId;
        return;
    }
    const node = network.indexOfId.get(stationId);
    if (node === undefined) return;
    showMessage('');
    showAround(node);
    setPageQuery('graph', queryOfStation(stationId));
}

/**
 * Opens at the station that came along, else the address's station or whole network, else a large one of the visitor's
 * country.
 */
async function open(homeCountry) {
    const query = queryOf(pageAddress('graph'));
    const linked = stationOfAddress(query);
    const found = linked === null ? undefined : await linkedIndex(linked, network.indexOfId, fetchStation);
    const country = await homeCountry;
    // The visitor may have picked one meanwhile
    if (centre >= 0) return;
    const carried = network.indexOfId.get(arrived);
    const node = carried ?? found ?? openingStation(network, country);
    if (carried === undefined && asksForWhole(query)) {
        // Where the stepper leads from there
        centre = node;
        await showWhole();
        return;
    }
    showAround(node);
    showMessage(carried === undefined && linked !== null && found === undefined
        ? t('graph.notFound', { name: nameOf(node) }) : '');
    if (carried !== undefined) setPageQuery('graph', queryOfStation(arrived));
    // A shared link names a station on purpose, so it goes on to the other pages too
    else if (found !== undefined) carry.chose('graph', network.stations[found].id);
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
    initGraphGestures(canvas, { part: () => shown, moved: followView, hover, tap: tapStation });
    new ResizeObserver(resizeCanvas).observe(canvas);
    new MutationObserver(painter.restyle).observe(document.documentElement, { attributeFilter: ['data-theme'] });
}

function nameOf(node) {
    const { id, name } = network.stations[node];
    return stationName(id, name);
}

function setLinksAway(value) {
    linksAway = clampLinksAway(value);
    depthInput.value = linksAway;
    enableSteps();
    if (centre < 0) return;
    // From the whole network, the stepper goes back to the station shown before
    showMessage('');
    if (asksForWhole(queryOf(pageAddress('graph')))) {
        setPageQuery('graph', queryOfStation(network.stations[centre].id));
    }
    showAround(centre);
}

function enableSteps() {
    fewerButton.disabled = linksAway <= 1;
    moreButton.disabled = linksAway >= MAX_LINKS_AWAY;
}

/** The visitor's own move, which the address follows, so the view can be shared. */
function moveTo(node) {
    const { id } = network.stations[node];
    setPageQuery('graph', queryOfStation(id));
    carry.chose('graph', id);
    showMessage('');
    showAround(node);
}

/** A click or tap moves to the station, unless it is the one the graph is around. */
function tapStation(partNode) {
    if (partNode !== shown.centre) moveTo(shown.nodes[partNode]);
}

/** Lays out the station's surroundings in a worker; the graph shown before stays until it has. */
function showAround(node) {
    asked++;
    centre = node;
    field.show(nameOf(node));
    document.getElementById('graphCountry').textContent = network.stations[node].country ?? '';
    const { nodes } = neighbourhood(network.adjacency, node, linksAway);
    const edges = subgraphEdges(network.edges, network.stations.length, nodes);
    worker?.terminate();
    worker = new Worker(new URL('./network-layout-worker.js', import.meta.url), { type: 'module' });
    worker.onmessage = ({ data }) => {
        worker.terminate();
        show(partOf(nodes, edges, data.positions));
    };
    worker.onerror = event => {
        console.error('Graph layout failed:', event.message);
        showMessage(t('graph.failed'));
    };
    worker.postMessage({ nodeCount: nodes.length, edges });
}

/** The whole network, once its positions are there; the view shown before stays until then, or if they don't come. */
async function showWhole() {
    const request = ++asked;
    showMessage(t('graph.loading'));
    let positions = null;
    let problem = 'graph.wholeOutdated';
    try {
        positions = await wholePositions(network);
    } catch (error) {
        console.error('Whole network request failed:', error);
        problem = 'graph.wholeFailed';
    }
    if (request !== asked) return;
    if (!positions) {
        showMessage(t(problem));
        // As the page opens there is no view to keep
        if (!shown) showAround(centre);
        return;
    }
    worker?.terminate();
    showMessage('');
    setPageQuery('graph', WHOLE_QUERY);
    field.show('');
    document.getElementById('graphCountry').textContent = '';
    show(partOf(network.stations.map((_, node) => node), network.edges, positions, -1));
}

/** A part as network-graph-canvas draws it; a station it is around comes first among its nodes. */
function partOf(nodes, edges, positions, partCentre = 0) {
    const degrees = degreesOf(nodes.length, edges);
    const feeds = byFeed
        ? feedColours(nodes.map(node => network.stations[node].id), GRAPH_COLOURS.length) : null;
    const colours = feeds?.colours ?? Uint8Array.from(nodes,
        node => colourOf.get(network.stations[node].country) ?? GRAPH_COLOURS.length);
    return {
        nodes, edges, positions, degrees, colours, feeds: feeds?.legend, centre: partCentre, view: null,
        adjacency: adjacencyOf(degrees, edges),
        linkGroups: linksByColour(edges, colours, GRAPH_COLOURS.length),
    };
}

function show(part) {
    shown = part;
    hovered = -1;
    count.textContent = fmtNumber(part.nodes.length);
    countUnit.textContent = t('board.stations', { count: part.nodes.length });
    showLegend(part, network.stations, colourOf);
    canvas.setAttribute('aria-label', t(part.centre < 0 ? 'graph.wholeCanvas' : 'graph.canvas'));
    showCaption(part.centre);
    // After the legend and caption, whose height the view leaves free
    if (size.width > 0) part.view = fitted(part);
    painter.redraw();
}

/** The whole part in the canvas above the footer. The whole network keeps north up, so it is never turned. */
function fitted(part) {
    return fitView(boundsOf(part.positions), size.width, size.height - footer.offsetHeight, FIT_PADDING_PX,
        part.centre >= 0);
}

/**
 * Names a station of the shown part and how many stations it is linked to, in the whole network; -1 names the whole
 * network itself.
 */
function showCaption(partNode) {
    if (partNode < 0) {
        caption.innerHTML = `<strong>${escapeHtml(t('graph.whole'))}</strong> ${escapeHtml(t('graph.wholeHint'))}`;
        return;
    }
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
    painter.redraw();
}

/** Only the whole network is too large to be drawn anew at each move. */
function followView(held) {
    if (shown.centre < 0) painter.follow(held);
    else painter.redraw();
}

function hover(partNode) {
    if (partNode === hovered || !shown) return;
    hovered = partNode;
    canvas.classList.toggle('is-hovering', partNode >= 0);
    showCaption(partNode >= 0 ? partNode : shown.centre);
    painter.redraw();
}
