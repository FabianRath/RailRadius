import { fetchAdminNetworkGraph } from './api.js';
import { boundsOfStations, fitTransform, screenPoint } from './network-graph-rules.js';
import { cssVar } from './util.js';

const ZOOM_FACTOR = 1.2;
const MIN_SCALE = 0.1;
const MAX_SCALE = 10000;
const canvas = document.getElementById('networkGraphCanvas');
const context = canvas.getContext('2d');
const status = document.getElementById('networkGraphStatus');
const hoverStatus = document.getElementById('networkGraphHover');
const refreshButton = document.getElementById('networkGraphRefresh');
const fitButton = document.getElementById('networkGraphFit');

let graph = null;
let bounds = null;
let transform = null;
let drag = null;
let hoveredStation = -1;
let connectionCounts = [];

export function initNetworkGraph() {
    refreshButton.addEventListener('click', refreshNetworkGraph);
    fitButton.addEventListener('click', fitNetwork);
    canvas.addEventListener('pointerdown', beginPan);
    canvas.addEventListener('pointermove', movePointer);
    canvas.addEventListener('pointerup', endPan);
    canvas.addEventListener('pointercancel', endPan);
    canvas.addEventListener('wheel', zoomAtPointer, { passive: false });
    new ResizeObserver(resizeCanvas).observe(canvas);
}

export function showNetworkGraph() {
    if (graph === null) {
        refreshNetworkGraph();
        return;
    }
    resizeCanvas();
}

async function refreshNetworkGraph() {
    refreshButton.disabled = true;
    status.textContent = 'Loading network graph…';
    try {
        graph = await fetchAdminNetworkGraph();
        bounds = boundsOfStations(graph.stations);
        connectionCounts = connectionCountsOf(graph);
        resizeCanvas();
        const omitted = graph.stationsWithoutCoordinates + graph.connectionsWithoutCoordinates;
        status.textContent = `${graph.stations.length.toLocaleString()} located stations · `
            + `${graph.connections.length.toLocaleString()} station pairs`
            + (omitted ? ` · ${graph.stationsWithoutCoordinates.toLocaleString()} stations and `
                + `${graph.connectionsWithoutCoordinates.toLocaleString()} connections lack coordinates` : '');
    } catch (error) {
        graph = null;
        bounds = null;
        transform = null;
        connectionCounts = [];
        hoverStatus.textContent = 'Hover over a station for details.';
        status.textContent = `Network graph failed to load: ${error.message}`;
        draw();
    } finally {
        refreshButton.disabled = false;
    }
}

function resizeCanvas() {
    const { width, height } = canvas.getBoundingClientRect();
    if (width === 0 || height === 0) return;
    const pixelRatio = window.devicePixelRatio || 1;
    canvas.width = Math.round(width * pixelRatio);
    canvas.height = Math.round(height * pixelRatio);
    context.setTransform(pixelRatio, 0, 0, pixelRatio, 0, 0);
    fitNetwork();
}

function fitNetwork() {
    if (!graph || !bounds) {
        draw();
        return;
    }
    transform = fitTransform(bounds, canvas.clientWidth, canvas.clientHeight);
    draw();
}

function draw() {
    const width = canvas.clientWidth;
    const height = canvas.clientHeight;
    context.clearRect(0, 0, width, height);
    if (!graph || !transform) return;
    drawConnections();
    drawStations();
}

function drawConnections() {
    context.beginPath();
    for (const { from, to } of graph.connections) {
        const start = screenPoint(graph.stations[from], transform);
        const end = screenPoint(graph.stations[to], transform);
        context.moveTo(start.x, start.y);
        context.lineTo(end.x, end.y);
    }
    context.strokeStyle = cssVar('--muted');
    context.globalAlpha = 0.6;
    context.lineWidth = Math.max(1, Math.min(1.5, transform.scale * 0.015));
    context.stroke();
    context.globalAlpha = 1;
}

function drawStations() {
    context.fillStyle = cssVar('--accent');
    const radius = Math.max(1.5, Math.min(4, transform.scale * 0.04));
    context.beginPath();
    for (let index = 0; index < graph.stations.length; index++) {
        if (index === hoveredStation) continue;
        const point = screenPoint(graph.stations[index], transform);
        context.moveTo(point.x + radius, point.y);
        context.arc(point.x, point.y, radius, 0, 2 * Math.PI);
    }
    context.fill();
    if (hoveredStation < 0) return;
    const point = screenPoint(graph.stations[hoveredStation], transform);
    context.beginPath();
    context.arc(point.x, point.y, radius + 2, 0, 2 * Math.PI);
    context.fill();
}

function beginPan(event) {
    if (event.button !== 0 || !transform) return;
    drag = { x: event.clientX, y: event.clientY };
    canvas.setPointerCapture(event.pointerId);
    canvas.classList.add('is-panning');
}

function movePointer(event) {
    if (!graph || !transform) return;
    if (drag) {
        transform.offsetX += event.clientX - drag.x;
        transform.offsetY += event.clientY - drag.y;
        drag = { x: event.clientX, y: event.clientY };
        draw();
        return;
    }
    const rect = canvas.getBoundingClientRect();
    const nextHoveredStation = nearestStation(event.clientX - rect.left, event.clientY - rect.top);
    if (nextHoveredStation === hoveredStation) return;
    hoveredStation = nextHoveredStation;
    canvas.classList.toggle('is-hovering', hoveredStation >= 0);
    hoverStatus.textContent = hoveredStation < 0
        ? 'Hover over a station for details.'
        : stationDescription(graph.stations[hoveredStation], connectionCounts[hoveredStation]);
    draw();
}

function endPan() {
    drag = null;
    canvas.classList.remove('is-panning');
    canvas.classList.remove('is-hovering');
}

function zoomAtPointer(event) {
    if (!transform) return;
    event.preventDefault();
    const rect = canvas.getBoundingClientRect();
    const x = event.clientX - rect.left;
    const y = event.clientY - rect.top;
    const factor = event.deltaY < 0 ? ZOOM_FACTOR : 1 / ZOOM_FACTOR;
    const scale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, transform.scale * factor));
    const appliedFactor = scale / transform.scale;
    transform.offsetX = x - (x - transform.offsetX) * appliedFactor;
    transform.offsetY = y - (y - transform.offsetY) * appliedFactor;
    transform.scale = scale;
    draw();
}

function nearestStation(x, y) {
    let nearest = -1;
    let distance = 12;
    graph.stations.forEach((station, index) => {
        const point = screenPoint(station, transform);
        const candidate = Math.hypot(point.x - x, point.y - y);
        if (candidate < distance) {
            nearest = index;
            distance = candidate;
        }
    });
    return nearest;
}

function connectionCountsOf(network) {
    const counts = new Uint32Array(network.stations.length);
    network.connections.forEach(({ from, to }) => {
        counts[from]++;
        counts[to]++;
    });
    return counts;
}

function stationDescription(station, connectionCount) {
    return `${station.name} (${station.id}) · ${connectionCount} station pairs`;
}
