// Where the landscape's sea and large lakes lie (#371), from the `water` layer of the base map's tiles, so the flat
// water ends at the coast the map draws. For scripts/water-mask.mjs.
import { featuresOf } from './mvt.mjs';

// The coarsest tiles that keep København and Helsingborg on land; about 200 of them cover Europe
export const WATER_ZOOM = 6;
// The sea and the lakes; rivers and ponds are a layer of their own and follow the terrain, or every city on a river
// would be cut in two
const WATER_LAYER = 'water';
const MIN_AREA_KM2 = 50;

/** [z, x, y] of the tiles that cover the grid. */
export function waterTilesOver({ left, top, cell, width, height }) {
    const tiles = 2 ** WATER_ZOOM;
    const indexOf = position => Math.max(0, Math.min(tiles - 1, Math.floor(position * tiles)));
    const covering = [];
    for (let x = indexOf(left); x <= indexOf(left + width * cell); x++) {
        for (let y = indexOf(top); y <= indexOf(top + height * cell); y++) covering.push([WATER_ZOOM, x, y]);
    }
    return covering;
}

/** Marks the grid's cells in the sea or a large lake with 1. tiles: { z, x, y, bytes } each. */
export function waterMask(grid, tiles) {
    const mask = new Uint8Array(grid.width * grid.height);
    for (const { z, x, y, bytes } of tiles) {
        const gridAt = (tile, share, start) => ((tile + share) / 2 ** z - start) / grid.cell;
        for (const { parts } of featuresOf(bytes, WATER_LAYER)) {
            fill(grid, mask, parts.map(ring =>
                ring.map(([across, down]) => [gridAt(x, across, grid.left), gridAt(y, down, grid.top)])));
        }
    }
    dropSmallWaters(grid, mask);
    return mask;
}

/** Fills the area between the rings (even-odd, so a ring within another is an island). */
function fill({ width, height }, mask, rings) {
    const crossingsByRow = new Map();
    for (const ring of rings) {
        ring.forEach(([x1, y1], index) => {
            const [x2, y2] = ring[(index + 1) % ring.length];
            const end = Math.min(height, Math.max(y1, y2));
            for (let row = Math.max(0, Math.ceil(Math.min(y1, y2))); row < end; row++) {
                if (!crossingsByRow.has(row)) crossingsByRow.set(row, []);
                crossingsByRow.get(row).push(x1 + (x2 - x1) * (row - y1) / (y2 - y1));
            }
        });
    }
    for (const [row, crossings] of crossingsByRow) {
        crossings.sort((a, b) => a - b);
        for (let i = 0; i + 1 < crossings.length; i += 2) {
            const from = Math.max(0, Math.ceil(crossings[i]));
            const to = Math.min(width, Math.ceil(crossings[i + 1]));
            if (from < to) mask.fill(1, row * width + from, row * width + to);
        }
    }
}

/**
 * The tiles do not say which water is sea, so whatever is small goes: small lakes, and a corner of the sea that the
 * grid cuts off. Measured on the grid, as the tiles cut a lake into pieces.
 */
function dropSmallWaters({ width, cellKm }, mask) {
    const minCells = MIN_AREA_KM2 / cellKm ** 2;
    const seen = new Uint8Array(mask.length);
    for (let start = 0; start < mask.length; start++) {
        if (!mask[start] || seen[start]) continue;
        const water = [start];
        seen[start] = 1;
        for (let next = 0; next < water.length; next++) {
            const i = water[next];
            // Not across the grid's left and right edge, which are not neighbours
            const beside = [i % width > 0 ? i - 1 : -1, i % width < width - 1 ? i + 1 : -1];
            for (const neighbour of [...beside, i - width, i + width]) {
                if (!mask[neighbour] || seen[neighbour]) continue;
                seen[neighbour] = 1;
                water.push(neighbour);
            }
        }
        if (water.length < minCells) for (const i of water) mask[i] = 0;
    }
}
