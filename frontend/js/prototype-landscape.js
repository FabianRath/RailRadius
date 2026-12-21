// PROTOTYPE, throwaway: see prototype-landscape.html
import { Map as MapLibreMap, NavigationControl, addProtocol } from '../vendor/v1/maplibre-gl/maplibre-gl.mjs';
import { fetchAdminNetworkGraph, setAdminToken } from './api.js';
import {
    boundsOf, distanceKm, heightField, heightScale, latitudeOf, longitudeOf, mercatorX, mercatorY, sample, widthKm,
    WIDE_KM,
} from './prototype-landscape-field.js';

const VARIANTS = {
    relief: { name: 'A · Relief', explain: 'Peaks are stations, ridges are lines: the more trains a day, the higher. '
        + 'Right-drag to tilt and turn.' },
    skyline: { name: 'B · Skyline', explain: 'Each station is a tower and each line a wall: the more trains a day, the '
        + 'higher. Right-drag to tilt and turn.' },
    ridges: { name: 'C · Ridgelines', explain: 'Slices from north to south: the more trains a day, the higher the line.' },
};
// Trains per day at which the colour changes and a contour runs
const LEVELS = [0, 10, 40, 100, 220, 450, 800];
const COLOURS = [[122, 153, 112], [167, 184, 122], [222, 208, 143], [213, 166, 98], [173, 110, 68], [128, 82, 70],
    [250, 248, 244]];
const NIGHT = ['#27435c', '#2f6f86', '#3fa39a', '#9ccb6b', '#f2c84b', '#f58a3c', '#ff5a5f'];
const PEAK_METRES = 20000;
const RELIEF_EXAGGERATION = 2.6;
const TOWER_METRES = 75000;
const HIT_PX = 14;
const ROWS = 95;

const byId = id => document.getElementById(id);
const tip = byId('tip');
const names = Object.keys(VARIANTS);
let variant = new URLSearchParams(location.search).get('variant');
if (!VARIANTS[variant]) variant = 'relief';

// The dev profile's fixed token
let skylineBuilt = false;
setAdminToken('dev');
const { stations, stretches: lines } = await fetchAdminNetworkGraph();
const timings = {};
let started = performance.now();
const scale = heightScale(stations);
const field = heightField(stations, lines, scale, boundsOf(stations));
const { bounds } = field;
lap('heights');
const relief = reliefCanvas();
lap('colours');
const labels = labelled();
lap('labels');
const buildMs = Object.values(timings).reduce((sum, ms) => sum + ms);
window.prototypeTimings = timings;
byId('stats').textContent = `${stations.length.toLocaleString('en')} stations, ${lines.length.toLocaleString('en')} `
    + `stretches of line (${lines.filter(line => !line.onTrack).length} without track data), average day. `
    + `Terrain built in ${buildMs} ms.`;

addProtocol('landscape', async ({ url }) => {
    const [z, x, y] = url.split('://')[1].split('/').map(Number);
    return { data: await createImageBitmap(demTile(z, x, y)) };
});

const box = [[longitudeOf(bounds.left), latitudeOf(bounds.bottom)], [longitudeOf(bounds.right), latitudeOf(bounds.top)]];
const map = new MapLibreMap({
    container: 'map', style: mapStyle(), bounds: box, maxPitch: 80, maxZoom: 11,
    attributionControl: { compact: true },
});
window.prototypeMap = map;
map.addControl(new NavigationControl({ visualizePitch: true }), 'top-right');
map.once('style.load', start);

function start() {
    map.on('mousemove', event => tipAt(event.point, nearestOnMap(event.point)));
    map.on('mouseout', () => { tip.hidden = true; });
    byId('prev').onclick = () => step(-1);
    byId('next').onclick = () => step(1);
    byId('height').oninput = applyHeight;
    map.on('zoomend', () => { if (variant === 'relief') applyHeight(); });
    addEventListener('keydown', event => {
        if (event.target.matches?.('input, canvas')) return;
        if (event.key === 'ArrowLeft') step(-1);
        if (event.key === 'ArrowRight') step(1);
    });
    addEventListener('resize', () => { if (variant === 'ridges') drawRidges(); });
    byId('ridges').addEventListener('mousemove', event => {
        const point = { x: event.offsetX, y: event.offsetY };
        tipAt(point, nearestOnRidges(point));
    });
    // All of Europe at once leaves the mountains too small to see, so start on its busiest part
    if (widthKm(bounds) > WIDE_KM) map.jumpTo({ center: [8.5, 48.6], zoom: 4.9 });
    show(variant);
}

function lap(name) {
    timings[name] = Math.round(performance.now() - started);
    started = performance.now();
}

function step(by) {
    show(names[(names.indexOf(variant) + by + names.length) % names.length]);
}

function show(next) {
    variant = next;
    history.replaceState(null, '', `?variant=${variant}`);
    byId('variantName').textContent = VARIANTS[variant].name;
    byId('explain').textContent = VARIANTS[variant].explain;
    byId('ridges').hidden = variant !== 'ridges';
    tip.hidden = true;
    drawLegend();
    for (const layer of map.getStyle().layers) {
        const only = layer.metadata?.only;
        if (only) map.setLayoutProperty(layer.id, 'visibility', only === variant ? 'visible' : 'none');
    }
    applyHeight();
    if (variant !== 'ridges') map.easeTo({ pitch: variant === 'relief' ? 55 : 60, bearing: -12, duration: 600 });
}

function applyHeight() {
    // Seen from farther out, the mountains grow, or all of Europe would look flat
    const factor = Number(byId('height').value) * 2 ** Math.max(0, Math.min(2, 6.2 - map.getZoom()));
    map.setTerrain(variant === 'relief' && factor > 0
        ? { source: 'heights', exaggeration: RELIEF_EXAGGERATION * factor } : null);
    if (variant === 'skyline') {
        if (!skylineBuilt) {
            skylineBuilt = true;
            map.getSource('towers').setData(collection(stations.map(tower)));
            map.getSource('walls').setData(collection(lines.flatMap(walls)));
        }
        for (const id of ['towers', 'walls']) {
            map.setPaintProperty(id, 'fill-extrusion-height', ['*', ['get', 'height'], TOWER_METRES * factor]);
        }
    }
    if (variant === 'ridges') drawRidges();
}

function drawLegend() {
    byId('legend').hidden = variant === 'ridges';
    byId('legend').replaceChildren(...LEVELS.map((level, i) => {
        const entry = document.createElement('span');
        const swatch = document.createElement('i');
        swatch.style.background = variant === 'relief' ? rgb(COLOURS[i]) : NIGHT[i];
        entry.append(swatch, i === LEVELS.length - 1 ? `${level}+` : String(level));
        return entry;
    }));
}

function rgb(colour) {
    return `rgb(${colour.join(',')})`;
}

function mapStyle() {
    const nightOf = ['step', ['get', 'trains'], NIGHT[0],
        ...LEVELS.slice(1).flatMap((level, i) => [level, NIGHT[i + 1]])];
    const boundary = ['all', ['==', ['get', 'admin_level'], 2], ['!=', ['get', 'maritime'], 1]];
    // A name shows once its station is the busiest for this many km around, fewer as the map zooms in
    const roomy = ['>=', ['get', 'aloneKm'], ['step', ['zoom'], 190, 4, 120, 5, 70, 6, 38, 7, 18, 8, 8, 9, 0]];
    const label = (only, text, halo) => ({
        id: `names-${only}`, type: 'symbol', source: 'labels', metadata: { only }, filter: roomy,
        layout: {
            'text-field': ['get', 'name'], 'text-font': ['Noto Sans Regular'], 'symbol-sort-key': ['-', ['get', 'trains']],
            'text-size': ['interpolate', ['linear'], ['get', 'height'], 0.1, 11, 1, 17], 'text-anchor': 'bottom',
            'text-offset': [0, -0.5],
        },
        paint: { 'text-color': text, 'text-halo-color': halo, 'text-halo-width': 1.6 },
    });
    return {
        version: 8,
        glyphs: 'https://tiles.openfreemap.org/fonts/{fontstack}/{range}.pbf',
        sky: { 'sky-color': '#9db4c4', 'horizon-color': '#dfe5e2', 'fog-color': '#dfe5e2', 'sky-horizon-blend': 0.6 },
        sources: {
            base: { type: 'vector', url: 'https://tiles.openfreemap.org/planet' },
            heights: { type: 'raster-dem', tiles: ['landscape://{z}/{x}/{y}'], tileSize: 256, minzoom: 0, maxzoom: 9,
                encoding: 'terrarium' },
            relief: { type: 'canvas', canvas: relief, animate: false, coordinates: [
                [box[0][0], box[1][1]], [box[1][0], box[1][1]], [box[1][0], box[0][1]], [box[0][0], box[0][1]]] },
            labels: { type: 'geojson', data: collection(labels.map(station => ({
                type: 'Feature', geometry: { type: 'Point', coordinates: [station.longitude, station.latitude] },
                properties: { name: station.name, trains: station.trainsPerDay, height: scale(station.trainsPerDay),
                    aloneKm: station.aloneKm },
            }))) },
            lines: { type: 'geojson', data: collection(lines.map(line => ({
                type: 'Feature', properties: { height: scale(line.trainsPerDay) },
                geometry: { type: 'LineString', coordinates: line.points },
            }))) },
            towers: { type: 'geojson', data: collection([]) },
            walls: { type: 'geojson', data: collection([]) },
        },
        layers: [
            { id: 'land', type: 'background', metadata: { only: 'relief' },
                paint: { 'background-color': rgb(COLOURS[0]) } },
            { id: 'night', type: 'background', metadata: { only: 'skyline' }, paint: { 'background-color': '#10151c' } },
            { id: 'relief', type: 'raster', source: 'relief', metadata: { only: 'relief' },
                paint: { 'raster-fade-duration': 0 } },
            { id: 'water', type: 'fill', source: 'base', 'source-layer': 'water', metadata: { only: 'relief' },
                paint: { 'fill-color': '#6f9db5', 'fill-opacity': 0.75 } },
            { id: 'rails', type: 'line', source: 'lines', metadata: { only: 'relief' }, paint: { 'line-color': '#3a2a22',
                'line-opacity': 0.55, 'line-width': ['interpolate', ['linear'], ['get', 'height'], 0, 0.4, 1, 2.2] } },
            { id: 'border-day', type: 'line', source: 'base', 'source-layer': 'boundary', metadata: { only: 'relief' },
                filter: boundary, paint: { 'line-color': '#4b3b52', 'line-width': 1.6, 'line-dasharray': [4, 2] } },
            { id: 'border-night', type: 'line', source: 'base', 'source-layer': 'boundary', metadata: { only: 'skyline' },
                filter: boundary, paint: { 'line-color': '#5c6b7e', 'line-width': 1.4 } },
            ...['walls', 'towers'].map(id => ({ id, type: 'fill-extrusion', source: id, metadata: { only: 'skyline' },
                paint: { 'fill-extrusion-color': nightOf, 'fill-extrusion-opacity': id === 'walls' ? 0.75 : 0.95,
                    'fill-extrusion-height': 0 } })),
            label('relief', '#241a16', '#f6f1e4'),
            label('skyline', '#f3f3f3', '#10151c'),
        ],
    };
}

function collection(features) {
    return { type: 'FeatureCollection', features };
}

function tower(station) {
    const radius = 1.1 + 1.6 * scale(station.trainsPerDay);
    const ring = Array.from({ length: 9 }, (_, i) =>
        offset(station, radius * Math.cos(i % 8 * Math.PI / 4), radius * Math.sin(i % 8 * Math.PI / 4)));
    return { type: 'Feature', geometry: { type: 'Polygon', coordinates: [ring] },
        properties: { trains: station.trainsPerDay, height: scale(station.trainsPerDay) } };
}

/** One wall per piece of the line, on points at least 1 km apart. */
function walls(line) {
    const points = line.points.map(([longitude, latitude]) => ({ longitude, latitude }));
    const kept = [points[0]];
    for (const point of points.slice(1, -1)) if (distanceKm(kept.at(-1), point) > 1) kept.push(point);
    kept.push(points.at(-1));
    return kept.slice(1).map((point, i) => wall(kept[i], point, line));
}

function wall(a, b, line) {
    const dx = (b.longitude - a.longitude) * Math.cos(a.latitude * Math.PI / 180);
    const dy = b.latitude - a.latitude;
    const length = Math.hypot(dx, dy) || 1;
    const [x, y] = [-dy / length * 0.45, dx / length * 0.45];
    const ring = [offset(a, x, y), offset(b, x, y), offset(b, -x, -y), offset(a, -x, -y), offset(a, x, y)];
    return { type: 'Feature', geometry: { type: 'Polygon', coordinates: [ring] },
        properties: { trains: line.trainsPerDay, height: 0.6 * scale(line.trainsPerDay) } };
}

function offset(station, eastKm, northKm) {
    return [station.longitude + eastKm / 111.2 / Math.cos(station.latitude * Math.PI / 180),
        station.latitude + northKm / 111.2];
}

/** The stations, busiest first, each with the distance to the nearest busier one (999 for none within ~300 km). */
function labelled() {
    const cells = new Map();
    const cellOf = (x, y) => x * 1000 + y;
    return [...stations].sort((a, b) => b.trainsPerDay - a.trainsPerDay).map(station => {
        const x = Math.floor(station.longitude);
        const y = Math.floor(station.latitude);
        let aloneKm = 999;
        // Rings of 1 degree cells, until no nearer one can follow (a degree of longitude is over 34 km up to 72 N)
        for (let ring = 0; ring <= 8 && (ring - 1) * 34 < aloneKm; ring++) {
            for (let dx = -ring; dx <= ring; dx++) {
                for (let dy = -ring; dy <= ring; dy++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) !== ring) continue;
                    for (const other of cells.get(cellOf(x + dx, y + dy)) ?? []) {
                        aloneKm = Math.min(aloneKm, distanceKm(station, other));
                    }
                }
            }
        }
        const own = cells.get(cellOf(x, y));
        if (own) own.push(station);
        else cells.set(cellOf(x, y), [station]);
        return { ...station, aloneKm };
    });
}

/** The height field painted from above: colours by height, light from the north-west, contours at the levels. */
function reliefCanvas() {
    const factor = widthKm(bounds) > WIDE_KM ? 1 : 2;
    const canvas = document.createElement('canvas');
    canvas.width = field.width * factor;
    canvas.height = field.height * factor;
    const context = canvas.getContext('2d');
    const image = context.createImageData(canvas.width, canvas.height);
    const tops = LEVELS.map(scale);
    for (let py = 0, i = 0; py < canvas.height; py++) {
        for (let px = 0; px < canvas.width; px++, i += 4) {
            const x = px / factor;
            const y = py / factor;
            const height = sample(field, x, y);
            const dx = sample(field, x + 1, y) - sample(field, x - 1, y);
            const dy = sample(field, x, y + 1) - sample(field, x, y - 1);
            let level = tops.length - 1;
            while (level > 0 && height < tops[level]) level--;
            const upper = Math.min(level + 1, tops.length - 1);
            const share = upper === level ? 0 : (height - tops[level]) / (tops[upper] - tops[level]);
            const slope = Math.hypot(dx, dy) / 2;
            // Pixels to the nearest contour, by the slope, so the line is equally thin on steep and gentle ground
            const toContour = Math.min(level > 0 ? height - tops[level] : 1, Math.abs(tops[upper] - height));
            const ink = Math.max(0, 1 - toContour / (slope + 1e-5) * factor) * 0.35;
            const light = Math.max(0.55, Math.min(1.3, 1 + (dx + dy) * 14)) * (1 - ink);
            for (let c = 0; c < 3; c++) {
                image.data[i + c] = (COLOURS[level][c] * (1 - share) + COLOURS[upper][c] * share) * light;
            }
            image.data[i + 3] = 255;
        }
    }
    context.putImageData(image, 0, 0);
    return canvas;
}

/** The height field as a terrarium-encoded elevation tile. */
function demTile(z, x, y) {
    const size = 256;
    const image = new ImageData(size, size);
    const pixel = 1 / 2 ** z / size;
    for (let row = 0, i = 0; row < size; row++) {
        const gridY = (y / 2 ** z + (row + 0.5) * pixel - bounds.top) / field.cell;
        for (let column = 0; column < size; column++, i += 4) {
            const gridX = (x / 2 ** z + (column + 0.5) * pixel - bounds.left) / field.cell;
            const metres = 32768 + sample(field, gridX, gridY) * PEAK_METRES;
            image.data[i] = metres >> 8;
            image.data[i + 1] = metres & 255;
            image.data[i + 2] = Math.floor(metres % 1 * 256);
            image.data[i + 3] = 255;
        }
    }
    return image;
}

function nearestOnMap(point) {
    let nearest = null;
    let nearestPx = HIT_PX;
    // Unprojecting the mouse once takes the terrain into account and is cheaper than projecting every station
    const ground = map.unproject(point);
    const here = { longitude: ground.lng, latitude: ground.lat };
    const kmPerPx = 40075 * Math.cos(ground.lat * Math.PI / 180) / 512 / 2 ** map.getZoom();
    for (const station of stations) {
        const px = distanceKm(station, here) / kmPerPx;
        if (px < nearestPx) [nearest, nearestPx] = [station, px];
    }
    return nearest;
}

function tipAt(point, station) {
    tip.hidden = !station;
    if (!station) return;
    tip.textContent = `${station.name}: ${Math.round(station.trainsPerDay)} trains a day`;
    tip.style.left = `${point.x + 14}px`;
    tip.style.top = `${point.y + 10}px`;
}

function ridgeView() {
    const { clientWidth: width, clientHeight: height } = byId('ridges');
    const left = 290;
    const top = 110;
    const fit = Math.min((width - left - 40) / field.width, (height - top - 90) / field.height);
    return { left: left + (width - left - 40 - field.width * fit) / 2, top, fit, width, height,
        lift: 110 * Number(byId('height').value) };
}

function drawRidges() {
    const canvas = byId('ridges');
    const view = ridgeView();
    canvas.width = view.width * devicePixelRatio;
    canvas.height = view.height * devicePixelRatio;
    const context = canvas.getContext('2d');
    context.scale(devicePixelRatio, devicePixelRatio);
    context.fillStyle = '#10151c';
    context.fillRect(0, 0, view.width, view.height);
    const colours = context.createLinearGradient(0, 0, 0, -view.lift || -1);
    NIGHT.forEach((colour, i) => colours.addColorStop(scale(LEVELS[i]), colour));
    const band = field.height / ROWS;
    for (let row = 0; row < ROWS; row++) {
        context.save();
        context.translate(view.left, view.top + (row + 1) * band * view.fit);
        context.beginPath();
        for (let px = 0; px <= field.width * view.fit; px++) {
            // The highest point of the row's band, so no peak falls between two slices
            let height = 0;
            for (let y = 0; y < band; y += 2) height = Math.max(height, sample(field, px / view.fit, row * band + y));
            context.lineTo(px, -height * view.lift);
        }
        context.fillStyle = '#10151c';
        context.fill();
        context.strokeStyle = colours;
        context.lineWidth = 1.2;
        context.stroke();
        context.restore();
    }
    drawRidgeNames(context, view);
}

function ridgePoint(station, view) {
    const x = (mercatorX(station.longitude) - bounds.left) / field.cell;
    const y = (mercatorY(station.latitude) - bounds.top) / field.cell;
    const band = field.height / ROWS;
    return { x: view.left + x * view.fit,
        y: view.top + (Math.floor(y / band) + 1) * band * view.fit - sample(field, x, y) * view.lift };
}

function drawRidgeNames(context, view) {
    context.font = '12px system-ui';
    context.textAlign = 'center';
    context.lineWidth = 4;
    context.strokeStyle = '#10151c';
    context.fillStyle = '#fff';
    const taken = [];
    for (const station of labels.filter(candidate => candidate.aloneKm > 45).slice(0, 40)) {
        const { x, y } = ridgePoint(station, view);
        const half = context.measureText(station.name).width / 2 + 6;
        if (taken.some(other => Math.abs(other.x - x) < other.half + half && Math.abs(other.y - y) < 18)) continue;
        taken.push({ x, y, half });
        context.strokeText(station.name, x, y - 7);
        context.fillText(station.name, x, y - 7);
    }
}

function nearestOnRidges(point) {
    const view = ridgeView();
    let nearest = null;
    let nearestPx = HIT_PX;
    for (const station of labels) {
        const { x, y } = ridgePoint(station, view);
        const px = Math.hypot(x - point.x, y - point.y);
        if (px < nearestPx) [nearest, nearestPx] = [station, px];
    }
    return nearest;
}
