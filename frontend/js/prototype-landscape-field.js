// PROTOTYPE, throwaway: turns stations and connections into a height field on a Web Mercator grid.
const KM_PER_DEGREE = 111.2;
const EARTH_KM = 40075;
const MIN_GRID_WIDTH = 2048;
const MAX_GRID_WIDTH = 4096;
const CELL_KM = 1;
// From this width on, the box is all of Europe rather than a few countries
export const WIDE_KM = 2500;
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

/** Height 0..1 for trains per day: a square root, or Vienna would flatten everything else. */
export function heightScale(stations) {
    const busiest = Math.max(...stations.map(station => station.trainsPerDay));
    return trains => Math.sqrt(trains / busiest);
}

export function widthKm({ left, right, top, bottom }) {
    return (right - left) * EARTH_KM * Math.cos(latitudeOf((top + bottom) / 2) * Math.PI / 180);
}

/** The box most stations lie in, so a few far ends of night trains don't shrink the rest. */
export function boundsOf(stations) {
    // Few countries: cut the far ends. Europe: Portugal and Lapland are the few, so keep all
    const cut = stations.length > 10000 ? 0 : 0.02;
    const range = values => {
        const sorted = values.sort((a, b) => a - b);
        return [sorted[Math.floor(sorted.length * cut)], sorted[Math.ceil(sorted.length * (1 - cut)) - 1]];
    };
    const [left, right] = range(stations.map(station => mercatorX(station.longitude)));
    const [top, bottom] = range(stations.map(station => mercatorY(station.latitude)));
    const padding = (right - left) * (cut ? 0.1 : 0.02);
    return { left: left - padding, right: right + padding, top: top - padding, bottom: bottom + padding };
}

export function heightField(stations, lines, scale, bounds) {
    const width = Math.round(Math.max(MIN_GRID_WIDTH, Math.min(MAX_GRID_WIDTH, widthKm(bounds) / CELL_KM)));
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
        const top = LINE_SHARE * scale(line.trainsPerDay);
        for (const [x, y] of along(line.points.map(([longitude, latitude]) => at({ longitude, latitude })), 2)) {
            stamp(width, height, x, y, ridge,
                (index, weight) => { if (top * weight > ridges[index]) ridges[index] = top * weight; });
        }
    }
    const values = new Float32Array(width * height);
    for (let i = 0; i < values.length; i++) values[i] = (powers[i] + ridges[i] ** 8) ** 0.125;
    return { width, height, values, bounds, cell };
}

/** Points every `step` along the line, and its last one. */
function* along(points, step) {
    let left = 0;
    for (let i = 1; i < points.length; i++) {
        const [x1, y1] = points[i - 1];
        const [x2, y2] = points[i];
        const length = Math.hypot(x2 - x1, y2 - y1);
        for (; left < length; left += step) {
            yield [x1 + (x2 - x1) * left / length, y1 + (y2 - y1) * left / length];
        }
        left -= length;
    }
    yield points.at(-1);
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
