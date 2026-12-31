// The landscape's height grid (#349, #465) as the page shows it: painted as a relief, cut into height tiles and
// searched for the station at a place. The server builds the heights (LandscapeField.java). DOM-free, so the worker and
// node --test can import it.
import { distanceKm } from './region-rules.js';

const LIGHT_STRENGTH = 14;
const MIN_LIGHT = 0.55;
const MAX_LIGHT = 1.3;
const CONTOUR_INK = 0.35;
// Terrarium encoding: metres + 32768 in the red and green byte, fractions in the blue one
const TERRARIUM_OFFSET = 32768;
const PEAK_METRES = 20000;
export const TILE_SIZE = 256;

/** Trains per day at which the relief's colour changes and a contour runs, one per --landscape-<n> colour. */
export const LEVELS = [0, 10, 40, 100, 220, 450, 800];

/** Height 0..1 for trains per day: a square root, or the busiest station would flatten everything else. */
export function heightScale(stations) {
    const busiest = stations.reduce((most, station) => Math.max(most, station.trainsPerDay), 0);
    return trainsPerDay => Math.sqrt(trainsPerDay / busiest);
}

/**
 * The height at a fractional grid position; 0 outside the grid. A grid holds its heights in steps, `unit` of a height
 * each.
 */
function heightAt({ width, height, heights, unit }, x, y) {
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
export function reliefPixels(field, colours, heightOf, fromRow, rows) {
    const { width, height, heights, cellKm, unit } = field;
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
