// The height field of the admin landscape (#349): stations as peaks, tracks as ridges, on a Web Mercator grid.
// DOM-free, so the worker and node --test can import it.
import { EARTH_KM, distanceKm } from './region-rules.js';

// The finest cell. All of Europe gets cells of about 1 km, as the grid has at most MAX_CELLS along its longer side, the
// largest texture every GPU takes
const MIN_CELL_KM = 0.5;
const MAX_CELLS = 4096;
const PEAK_SIGMA_KM = 9;
const RIDGE_SIGMA_KM = 6;
const KERNEL_SIGMAS = 3;
// A line's ridge stays below the peak a station with the same traffic gets
const RIDGE_SHARE = 0.75;
const RIDGE_STEP_CELLS = 2;
// Heights are joined as (a^8 + b^8)^(1/8), a smooth maximum
const JOIN_POWER = 8;
const LINES_PER_PROGRESS = 500;
// The land rises to its full height over this distance from the water. Around a station it falls from its full height
// over the same distance, or a station at the coast would lose its peak
const COAST_KM = 2;
const LIGHT_STRENGTH = 14;
const MIN_LIGHT = 0.55;
const MAX_LIGHT = 1.3;
const CONTOUR_INK = 0.35;
// Terrarium encoding: metres + 32768 in the red and green byte, fractions in the blue one
const TERRARIUM_OFFSET = 32768;
const PEAK_METRES = 20000;
export const TILE_SIZE = 256;
// No busier station within the searched rings; more than any zoom level asks for
const FAR_KM = 999;
const MAX_RINGS = 8;
// A degree of longitude is over 34 km up to 72° N, the landscape's northern end
const MIN_KM_PER_CELL_DEGREE = 34;

/** Trains per day at which the relief's colour changes and a contour runs, one per --landscape-<n> colour. */
export const LEVELS = [0, 10, 40, 100, 220, 450, 800];

export const mercatorX = longitude => (longitude + 180) / 360;
export const mercatorY = latitude =>
    0.5 - Math.log(Math.tan(Math.PI / 4 + latitude * Math.PI / 360)) / (2 * Math.PI);
const longitudeOf = x => x * 360 - 180;
const latitudeOf = y => Math.atan(Math.sinh(Math.PI * (1 - 2 * y))) * 180 / Math.PI;

const placeOf = ([longitude, latitude]) => ({ longitude, latitude });

/** The fractional column and row of a place in the grid. */
export const cellAt = ({ left, top, cell }, longitude, latitude) =>
    [(mercatorX(longitude) - left) / cell, (mercatorY(latitude) - top) / cell];

/** Height 0..1 for trains per day: a square root, or the busiest station would flatten everything else. */
export function heightScale(stations) {
    const busiest = stations.reduce((most, station) => Math.max(most, station.trainsPerDay), 0);
    return trainsPerDay => Math.sqrt(trainsPerDay / busiest);
}

/** The Mercator box around the places, with room for the mountains at its edges, and its grid of square cells. */
function gridAround(places) {
    const box = { left: 1, right: 0, top: 1, bottom: 0 };
    for (const { longitude, latitude } of places) {
        const x = mercatorX(longitude);
        const y = mercatorY(latitude);
        box.left = Math.min(box.left, x);
        box.right = Math.max(box.right, x);
        box.top = Math.min(box.top, y);
        box.bottom = Math.max(box.bottom, y);
    }
    const kmPerUnit = EARTH_KM * Math.cos(latitudeOf((box.top + box.bottom) / 2) * Math.PI / 180);
    const margin = KERNEL_SIGMAS * PEAK_SIGMA_KM / kmPerUnit;
    const left = box.left - margin;
    const top = box.top - margin;
    const across = box.right + margin - left;
    const down = box.bottom + margin - top;
    const longer = Math.max(across, down);
    const cell = Math.max(longer / MAX_CELLS, MIN_CELL_KM / kmPerUnit);
    const width = Math.round(across / cell);
    const height = Math.round(down / cell);
    return { left, top, cell, width, height, cellKm: cell * kmPerUnit };
}

/** The corners of the grid as [[west, south], [east, north]]. */
export function boundsOf({ left, top, cell, width, height }) {
    return [[longitudeOf(left), latitudeOf(top + height * cell)], [longitudeOf(left + width * cell), latitudeOf(top)]];
}

/**
 * The grid with the height 0..1 of each cell in `heights`. Neighbours are joined by a smooth maximum, so a peak is
 * about as high as its busiest station and a row of close stops doesn't pile up. Reports the share done.
 */
export function heightField(stations, stretches, onProgress = () => {}) {
    // A track may swing out beyond the outermost stations
    const grid = gridAround([...stations, ...stretches.flatMap(({ points }) => points.map(placeOf))]);
    const heightOf = heightScale(stations);

    const heights = new Float32Array(grid.width * grid.height);
    const peak = kernel(PEAK_SIGMA_KM / grid.cellKm);
    for (const { longitude, latitude, trainsPerDay } of stations) {
        const top = heightOf(trainsPerDay);
        stamp(grid, cellAt(grid, longitude, latitude), peak,
            (index, weight) => { heights[index] += (top * weight) ** JOIN_POWER; });
    }
    // A plain maximum among the ridges: the stamps along one line overlap and must not add up
    const ridges = new Float32Array(heights.length);
    const ridge = kernel(RIDGE_SIGMA_KM / grid.cellKm);
    stretches.forEach(({ points, trainsPerDay }, done) => {
        if (done % LINES_PER_PROGRESS === 0) onProgress(done / stretches.length);
        const top = RIDGE_SHARE * heightOf(trainsPerDay);
        for (const point of along(points.map(([longitude, latitude]) => cellAt(grid, longitude, latitude)))) {
            stamp(grid, point, ridge,
                (index, weight) => { if (top * weight > ridges[index]) ridges[index] = top * weight; });
        }
    });
    for (let i = 0; i < heights.length; i++) {
        heights[i] = (heights[i] + ridges[i] ** JOIN_POWER) ** (1 / JOIN_POWER);
    }
    return { ...grid, heights };
}

/**
 * Lowers the field to 0 on the water (its mask: above 0 on the sea and large lakes) and, over COAST_KM, towards it. A
 * station's own cell always counts as land, as a station on a pier or quay may lie in a cell of water.
 */
export function flattenWater(field, water, stations) {
    const { width, heights, cellKm } = field;
    const reach = COAST_KM / cellKm;
    const shares = new Float32Array(heights.length).fill(1);
    for (let i = 0; i < heights.length; i++) {
        if (!water[i]) continue;
        shares[i] = 0;
        if (water[i - 1] && water[i + 1] && water[i - width] && water[i + width]) continue;
        // The first cell of land is still 0: between it and the water the slope would rise out of the water
        forCellsAround(field, i % width, Math.floor(i / width), reach + 1, (index, distance) => {
            shares[index] = Math.min(shares[index], Math.max(0, distance - 1) / reach);
        });
    }
    for (const { longitude, latitude } of stations) {
        const [x, y] = cellAt(field, longitude, latitude).map(Math.round);
        forCellsAround(field, x, y, reach, (index, distance) => {
            if (distance === 0 || !water[index]) shares[index] = Math.max(shares[index], 1 - distance / reach);
        });
    }
    for (let i = 0; i < heights.length; i++) heights[i] *= shares[i];
}

/** Calls visit(cell index, distance in cells) for the grid's cells less than reach away. */
function forCellsAround({ width, height }, x, y, reach, visit) {
    const cells = Math.ceil(reach);
    for (let row = Math.max(0, y - cells); row <= Math.min(height - 1, y + cells); row++) {
        for (let column = Math.max(0, x - cells); column <= Math.min(width - 1, x + cells); column++) {
            const distance = Math.hypot(column - x, row - y);
            if (distance < reach) visit(row * width + column, distance);
        }
    }
}

/** Points every RIDGE_STEP_CELLS along the line, and its last one. */
function* along(points) {
    let next = 0;
    for (let i = 1; i < points.length; i++) {
        const [x1, y1] = points[i - 1];
        const [x2, y2] = points[i];
        const length = Math.hypot(x2 - x1, y2 - y1);
        for (; next < length; next += RIDGE_STEP_CELLS) {
            yield [x1 + (x2 - x1) * next / length, y1 + (y2 - y1) * next / length];
        }
        next -= length;
    }
    yield points.at(-1);
}

/** Weights around a point: a pointed top and a wide foot read as a mountain, a plain Gaussian as a blob. */
function kernel(sigma) {
    const radius = Math.ceil(KERNEL_SIGMAS * sigma);
    const size = 2 * radius + 1;
    const weights = new Float32Array(size * size);
    for (let y = -radius; y <= radius; y++) {
        for (let x = -radius; x <= radius; x++) {
            const distance = Math.hypot(x, y) / sigma;
            if (distance > KERNEL_SIGMAS) continue;
            weights[(y + radius) * size + x + radius] =
                Math.max(0, 0.55 * Math.exp(-1.5 * distance) + 0.45 * Math.exp(-distance * distance / 2) - 0.01);
        }
    }
    return { radius, size, weights };
}

/** Calls add(cell index, weight) for the grid's cells under the kernel. */
function stamp({ width, height }, [x, y], { radius, size, weights }, add) {
    const left = Math.round(x) - radius;
    const top = Math.round(y) - radius;
    for (let row = Math.max(0, -top); row < size && top + row < height; row++) {
        for (let column = Math.max(0, -left); column < size && left + column < width; column++) {
            const weight = weights[row * size + column];
            if (weight > 0) add((top + row) * width + left + column, weight);
        }
    }
}

/**
 * The height at a fractional grid position; 0 outside the grid. A grid may hold its heights in steps, `unit` of a
 * height each.
 */
export function heightAt({ width, height, heights, unit = 1 }, x, y) {
    if (!(x >= 0 && y >= 0 && x < width - 1 && y < height - 1)) return 0;
    const left = Math.floor(x);
    const top = Math.floor(y);
    const right = x - left;
    const down = y - top;
    const i = top * width + left;
    return unit * ((heights[i] * (1 - right) + heights[i + 1] * right) * (1 - down)
        + (heights[i + width] * (1 - right) + heights[i + width + 1] * right) * down);
}

/**
 * The field seen from above as RGBA pixels, one per cell: colours ([r, g, b] per LEVELS entry) blended by height, light
 * from the north-west, and a contour at each level. `rows` rows from `fromRow` on, so a large one can be painted in
 * parts.
 */
export function reliefPixels(field, colours, heightOf, fromRow = 0, rows = field.height - fromRow) {
    const { width, height, heights, cellKm, unit = 1 } = field;
    const pixels = new Uint8ClampedArray(4 * width * rows);
    const levelHeights = LEVELS.map(heightOf);
    const last = LEVELS.length - 1;
    for (let y = fromRow, i = fromRow * width, pixel = 0; y < fromRow + rows; y++) {
        for (let x = 0; x < width; x++, i++, pixel += 4) {
            const here = heights[i] * unit;
            const east = (heights[x < width - 1 ? i + 1 : i] - heights[x > 0 ? i - 1 : i]) * unit / 2;
            const south = (heights[y < height - 1 ? i + width : i] - heights[y > 0 ? i - width : i]) * unit / 2;
            let level = last;
            while (level > 0 && here < levelHeights[level]) level--;
            const upper = Math.min(level + 1, last);
            const share = upper === level ? 0
                : (here - levelHeights[level]) / (levelHeights[upper] - levelHeights[level]);
            // Cells to the nearest contour, by the slope, so the line is equally thin on steep and gentle ground
            const toContour = Math.min(level > 0 ? here - levelHeights[level] : 1,
                Math.abs(levelHeights[upper] - here));
            const ink = CONTOUR_INK * Math.max(0, 1 - toContour / (Math.sqrt(east * east + south * south) + 1e-5));
            const slopeToLight = 2 * (east + south) / cellKm;
            const light = Math.max(MIN_LIGHT, Math.min(MAX_LIGHT, 1 + slopeToLight * LIGHT_STRENGTH)) * (1 - ink);
            for (let c = 0; c < 3; c++) {
                pixels[pixel + c] = (colours[level][c] * (1 - share) + colours[upper][c] * share) * light;
            }
            pixels[pixel + 3] = 255;
        }
    }
    return pixels;
}

/** One map tile of the field as terrarium-encoded elevation, RGBA. */
export function elevationTile(field, z, x, y) {
    const pixels = new Uint8ClampedArray(4 * TILE_SIZE * TILE_SIZE);
    const tiles = 2 ** z;
    const gridAt = (tile, pixel, start) => ((tile + (pixel + 0.5) / TILE_SIZE) / tiles - start) / field.cell;
    for (let row = 0, i = 0; row < TILE_SIZE; row++) {
        const gridY = gridAt(y, row, field.top);
        for (let column = 0; column < TILE_SIZE; column++, i += 4) {
            const metres = TERRARIUM_OFFSET + PEAK_METRES * heightAt(field, gridAt(x, column, field.left), gridY);
            pixels[i] = metres >> 8;
            pixels[i + 1] = metres & 255;
            pixels[i + 2] = Math.floor(metres % 1 * 256);
            pixels[i + 3] = 255;
        }
    }
    return pixels;
}

/**
 * The stations, busiest first, each with `aloneKm`: the distance to the nearest busier one, FAR_KM without one in the
 * wider surroundings. The map names a station once that is far enough for its zoom.
 */
export function withAloneKm(stations) {
    const busierByCell = new Map();
    return [...stations].sort((a, b) => b.trainsPerDay - a.trainsPerDay).map(station => {
        const aloneKm = nearestKm(station, busierByCell);
        const cell = degreeCell(Math.floor(station.longitude), Math.floor(station.latitude));
        if (!busierByCell.has(cell)) busierByCell.set(cell, []);
        busierByCell.get(cell).push(station);
        return { ...station, aloneKm };
    });
}

/** Searches rings of 1° cells around the station until no nearer one can follow. */
function nearestKm(station, stationsByCell) {
    const x = Math.floor(station.longitude);
    const y = Math.floor(station.latitude);
    let nearest = FAR_KM;
    for (let ring = 0; ring <= MAX_RINGS && (ring - 1) * MIN_KM_PER_CELL_DEGREE < nearest; ring++) {
        for (const cell of cellsOfRing(x, y, ring)) {
            for (const other of stationsByCell.get(cell) ?? []) nearest = Math.min(nearest, distanceKm(station, other));
        }
    }
    return nearest;
}

function* cellsOfRing(x, y, ring) {
    for (let dx = -ring; dx <= ring; dx++) {
        const step = Math.abs(dx) === ring ? 1 : 2 * ring;
        for (let dy = -ring; dy <= ring; dy += step) yield degreeCell(x + dx, y + dy);
    }
}

const degreeCell = (x, y) => x * 1000 + y;

/** The line's ends and, between them, its points at least minKm apart; points are [lon, lat]. */
export function thinned(points, minKm) {
    const kept = [points[0]];
    for (const point of points.slice(1, -1)) {
        if (distanceKm(placeOf(kept.at(-1)), placeOf(point)) >= minKm) kept.push(point);
    }
    kept.push(points.at(-1));
    return kept;
}

/** The station closest to the place ({ longitude, latitude }), or null without one within maxKm. */
export function nearestStation(stations, place, maxKm) {
    let nearest = null;
    let nearestKmAway = maxKm;
    for (const station of stations) {
        const km = distanceKm(station, place);
        if (km < nearestKmAway) [nearest, nearestKmAway] = [station, km];
    }
    return nearest;
}
