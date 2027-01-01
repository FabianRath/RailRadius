// The landscape's height grid (#349, #465) as the page shows it: painted as a relief, cut into height tiles and
// searched for the station at a place. The server builds the heights (LandscapeField.java). DOM-free, so the worker and
// node --test can import it.
import { distanceKm } from './region-rules.js';

const LIGHT_STRENGTH = 14;
const MIN_LIGHT = 0.55;
const MAX_LIGHT = 1.3;
const CONTOUR_INK = 0.35;
// A contour reaches a grid cell to each side of its level, and in a tile no further than this many pixels, or it would
// widen into a band as the map zooms in
const CONTOUR_PX = 1.5;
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
 * Colours one pixel of the relief: colours ([r, g, b] per LEVELS entry) blended by height, light from the north-west,
 * and a contour at each level, contourCells to each side of it. `here` is the ground's height, `east` and `south` its
 * rise per grid cell.
 */
function reliefPainter({ cellKm }, colours, heightOf, contourCells) {
    const levelHeights = LEVELS.map(heightOf);
    const last = LEVELS.length - 1;
    return (pixels, pixel, here, east, south) => {
        let level = last;
        while (level > 0 && here < levelHeights[level]) level--;
        const upper = Math.min(level + 1, last);
        const share = upper === level ? 0
            : (here - levelHeights[level]) / (levelHeights[upper] - levelHeights[level]);
        // Cells to the nearest contour, by the slope, so the line is equally thin on steep and gentle ground
        const toContour = Math.min(level > 0 ? here - levelHeights[level] : 1, Math.abs(levelHeights[upper] - here));
        const ink = CONTOUR_INK
            * Math.max(0, 1 - toContour / (Math.sqrt(east * east + south * south) * contourCells + 1e-5));
        const slopeToLight = 2 * (east + south) / cellKm;
        const light = Math.max(MIN_LIGHT, Math.min(MAX_LIGHT, 1 + slopeToLight * LIGHT_STRENGTH)) * (1 - ink);
        for (let c = 0; c < 3; c++) {
            pixels[pixel + c] = (colours[level][c] * (1 - share) + colours[upper][c] * share) * light;
        }
        pixels[pixel + 3] = 255;
    };
}

/** The field seen from above as RGBA pixels, one per cell. `rows` rows from `fromRow` on, to paint it in parts. */
export function reliefPixels(field, colours, heightOf, fromRow, rows) {
    const { width, height, heights, unit } = field;
    const pixels = new Uint8ClampedArray(4 * width * rows);
    const paint = reliefPainter(field, colours, heightOf, 1);
    for (let y = fromRow, i = fromRow * width, pixel = 0; y < fromRow + rows; y++) {
        for (let x = 0; x < width; x++, i++, pixel += 4) {
            const east = (heights[x < width - 1 ? i + 1 : i] - heights[x > 0 ? i - 1 : i]) * unit / 2;
            const south = (heights[y < height - 1 ? i + width : i] - heights[y > 0 ? i - width : i]) * unit / 2;
            paint(pixels, pixel, heights[i] * unit, east, south);
        }
    }
    return pixels;
}

/**
 * One map tile of the relief as RGBA: as reliefPixels, but the height of every pixel is blended between the cells, so
 * no cell shows however near the map is. A pixel depends on its place alone, so neighbouring tiles meet.
 */
export function reliefTile(field, colours, heightOf, z, x, y) {
    const cellsPerPixel = 1 / (2 ** z * TILE_SIZE * field.cell);
    const paint = reliefPainter(field, colours, heightOf, Math.min(1, CONTOUR_PX * cellsPerPixel));
    return tilePixels(field, z, x, y, (pixels, pixel, gridX, gridY) => {
        const east = (heightAt(field, gridX + 1, gridY) - heightAt(field, gridX - 1, gridY)) / 2;
        const south = (heightAt(field, gridX, gridY + 1) - heightAt(field, gridX, gridY - 1)) / 2;
        paint(pixels, pixel, heightAt(field, gridX, gridY), east, south);
    });
}

/** The RGBA pixels of a map tile, each written by pixelAt from where its middle lies on the grid. */
function tilePixels(field, z, x, y, pixelAt) {
    const pixels = new Uint8ClampedArray(4 * TILE_SIZE * TILE_SIZE);
    const tiles = 2 ** z;
    const gridAt = (tile, pixel, start) => ((tile + (pixel + 0.5) / TILE_SIZE) / tiles - start) / field.cell;
    for (let row = 0, i = 0; row < TILE_SIZE; row++) {
        const gridY = gridAt(y, row, field.top);
        for (let column = 0; column < TILE_SIZE; column++, i += 4) {
            pixelAt(pixels, i, gridAt(x, column, field.left), gridY);
        }
    }
    return pixels;
}

/** One map tile of the field as terrarium-encoded elevation, RGBA. */
export function elevationTile(field, z, x, y) {
    return tilePixels(field, z, x, y, (pixels, i, gridX, gridY) => {
        const metres = TERRARIUM_OFFSET + PEAK_METRES * heightAt(field, gridX, gridY);
        pixels[i] = metres >> 8;
        pixels[i + 1] = metres & 255;
        pixels[i + 2] = Math.floor(metres % 1 * 256);
        pixels[i + 3] = 255;
    });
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
