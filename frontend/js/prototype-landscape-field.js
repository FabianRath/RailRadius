// PROTOTYPE, throwaway: turns stations and connections into a height field on a Web Mercator grid.
const KM_PER_DEGREE = 111.2;
const EARTH_KM = 40075;
const GRID_WIDTH = 2048;
const STATION_SIGMA_KM = 9;
const LINE_SIGMA_KM = 6;
// A line's ridge stays below the peak a station with the same traffic gets
const LINE_SHARE = 0.75;

export const mercatorX = longitude => (longitude + 180) / 360;
export const mercatorY = latitude =>
    0.5 - Math.log(Math.tan(Math.PI / 4 + latitude * Math.PI / 360)) / (2 * Math.PI);
export const longitudeOf = x => x * 360 - 180;
export const latitudeOf = y => Math.atan(Math.sinh(Math.PI * (1 - 2 * y))) * 180 / Math.PI;

export function distanceKm(a, b) {
    const dx = (a.longitude - b.longitude) * Math.cos((a.latitude + b.latitude) * Math.PI / 360);
    return Math.hypot(dx, a.latitude - b.latitude) * KM_PER_DEGREE;
}

/**
 * Trains per day on each stretch of line. A train that skips stations is led along the short hops other trains make,
 * so expresses add to the line they use instead of drawing a straight ridge across country.
 */
export function lineTraffic(stations, connections) {
    const adjacent = stations.map(() => []);
    for (const { from, to } of connections) {
        const cost = distanceKm(stations[from], stations[to]) ** 1.25;
        adjacent[from].push({ to, cost });
        adjacent[to].push({ to: from, cost });
    }
    const traffic = new Map();
    for (const { from, to, trainsPerDay } of connections) {
        const path = cheapestPath(stations, adjacent, from, to);
        for (let i = 1; i < path.length; i++) {
            const key = Math.min(path[i - 1], path[i]) * stations.length + Math.max(path[i - 1], path[i]);
            traffic.set(key, (traffic.get(key) ?? 0) + trainsPerDay);
        }
    }
    return [...traffic].map(([key, trainsPerDay]) =>
        ({ from: Math.floor(key / stations.length), to: key % stations.length, trainsPerDay }));
}

function cheapestPath(stations, adjacent, from, to) {
    const reachKm = 1.4 * distanceKm(stations[from], stations[to]);
    const best = new Map([[from, 0]]);
    const previous = new Map();
    const open = new Set([from]);
    while (open.size) {
        let node = null;
        for (const candidate of open) if (node === null || best.get(candidate) < best.get(node)) node = candidate;
        open.delete(node);
        if (node === to) break;
        for (const edge of adjacent[node]) {
            const cost = best.get(node) + edge.cost;
            if (cost >= (best.get(edge.to) ?? Infinity)) continue;
            const station = stations[edge.to];
            if (distanceKm(stations[from], station) + distanceKm(station, stations[to]) > reachKm + 0.01) continue;
            best.set(edge.to, cost);
            previous.set(edge.to, node);
            open.add(edge.to);
        }
    }
    const path = [to];
    while (path[0] !== from) path.unshift(previous.get(path[0]));
    return path;
}

/** Height 0..1 for trains per day: a square root, or Vienna would flatten everything else. */
export function heightScale(stations) {
    const busiest = Math.max(...stations.map(station => station.trainsPerDay));
    return trains => Math.sqrt(trains / busiest);
}

/** The box most stations lie in, so a few far ends of night trains don't shrink the rest. */
export function boundsOf(stations) {
    const range = values => {
        const sorted = values.sort((a, b) => a - b);
        return [sorted[Math.floor(sorted.length * 0.02)], sorted[Math.floor(sorted.length * 0.98)]];
    };
    const [left, right] = range(stations.map(station => mercatorX(station.longitude)));
    const [top, bottom] = range(stations.map(station => mercatorY(station.latitude)));
    const padding = (right - left) * 0.1;
    return { left: left - padding, right: right + padding, top: top - padding, bottom: bottom + padding };
}

export function heightField(stations, lines, scale, bounds) {
    const width = GRID_WIDTH;
    const cell = (bounds.right - bounds.left) / width;
    const height = Math.ceil((bounds.bottom - bounds.top) / cell);
    const middle = latitudeOf((bounds.top + bounds.bottom) / 2);
    const cellKm = cell * EARTH_KM * Math.cos(middle * Math.PI / 180);
    const at = station => [(mercatorX(station.longitude) - bounds.left) / cell,
        (mercatorY(station.latitude) - bounds.top) / cell];

    // Eighth powers are added: a smooth maximum, so a peak is about as high as its busiest station and a row of close
    // stops doesn't pile up
    const powers = new Float32Array(width * height);
    const peak = kernel(STATION_SIGMA_KM / cellKm);
    for (const station of stations) {
        const top = scale(station.trainsPerDay);
        stamp(width, height, ...at(station), peak, (index, weight) => { powers[index] += (top * weight) ** 8; });
    }
    const ridge = kernel(LINE_SIGMA_KM / cellKm);
    const ridges = new Float32Array(width * height);
    for (const line of lines) {
        const [x1, y1] = at(stations[line.from]);
        const [x2, y2] = at(stations[line.to]);
        const top = LINE_SHARE * scale(line.trainsPerDay);
        const steps = Math.ceil(Math.hypot(x2 - x1, y2 - y1) / 2) || 1;
        for (let step = 0; step <= steps; step++) {
            stamp(width, height, x1 + (x2 - x1) * step / steps, y1 + (y2 - y1) * step / steps, ridge,
                (index, weight) => { if (top * weight > ridges[index]) ridges[index] = top * weight; });
        }
    }
    const values = new Float32Array(width * height);
    for (let i = 0; i < values.length; i++) values[i] = (powers[i] + ridges[i] ** 8) ** 0.125;
    return { width, height, values, bounds, cell };
}

function kernel(sigma) {
    const radius = Math.ceil(3 * sigma);
    const size = 2 * radius + 1;
    const weights = new Float32Array(size * size);
    for (let y = -radius; y <= radius; y++) {
        for (let x = -radius; x <= radius; x++) {
            const distance = Math.hypot(x, y) / sigma;
            // Pointed top and wide foot: reads as a mountain, where a plain Gaussian reads as a blob
            weights[(y + radius) * size + x + radius] = distance > 3 ? 0
                : 0.55 * Math.exp(-1.5 * distance) + 0.45 * Math.exp(-distance * distance / 2) - 0.01;
        }
    }
    return { radius, size, weights };
}

function stamp(width, height, centreX, centreY, { radius, size, weights }, add) {
    const cx = Math.round(centreX);
    const cy = Math.round(centreY);
    for (let y = Math.max(0, cy - radius); y <= Math.min(height - 1, cy + radius); y++) {
        for (let x = Math.max(0, cx - radius); x <= Math.min(width - 1, cx + radius); x++) {
            const weight = weights[(y - cy + radius) * size + x - cx + radius];
            if (weight > 0) add(y * width + x, weight);
        }
    }
}

/** The height at a fractional grid position; 0 outside. */
export function sample({ width, height, values }, x, y) {
    if (x < 0 || y < 0 || x >= width - 1 || y >= height - 1) return 0;
    const left = x | 0;
    const top = y | 0;
    const fx = x - left;
    const fy = y - top;
    const i = top * width + left;
    return (values[i] * (1 - fx) + values[i + 1] * fx) * (1 - fy)
        + (values[i + width] * (1 - fx) + values[i + width + 1] * fx) * fy;
}
