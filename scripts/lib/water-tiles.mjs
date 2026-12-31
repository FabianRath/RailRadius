// Where the landscape's sea and large lakes lie (#371), from the `water` layer of the map's own vector tiles, so the
// flat water ends at the coast the map draws. For scripts/water-mask.mjs.
import { featuresOf } from './mvt.mjs';

// The coarsest tiles that keep København and Helsingborg on land; about 110 of them cover Europe
const WATER_ZOOM = 6;
const WATER_LAYER = 'water';
const SEA = 1;
const LAKE = 2;
// Rivers and ponds follow the terrain, or every city on a river would be cut in two
const FLAT_CLASSES = { ocean: SEA, lake: LAKE };
const MIN_LAKE_KM2 = 50;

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

/** Marks the grid's cells in the sea or a large lake with a number above 0. tiles: { z, x, y, bytes } each. */
export function waterMask(grid, tiles) {
    const mask = new Uint8Array(grid.width * grid.height);
    for (const { z, x, y, bytes } of tiles) {
        const gridAt = (tile, share, start) => ((tile + share) / 2 ** z - start) / grid.cell;
        for (const { kind, rings } of waterAreas(bytes)) {
            fill(grid, mask, kind, rings.map(ring =>
                ring.map(([across, down]) => [gridAt(x, across, grid.left), gridAt(y, down, grid.top)])));
        }
    }
    dropSmallLakes(grid, mask);
    return mask;
}

/** Fills the area between the rings (even-odd, so a ring within another is an island). */
function fill({ width, height }, mask, kind, rings) {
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
            if (from < to) mask.fill(kind, row * width + from, row * width + to);
        }
    }
}

/** Measured on the grid, as the tiles cut a lake into pieces. */
function dropSmallLakes({ width, cellKm }, mask) {
    const minCells = MIN_LAKE_KM2 / cellKm ** 2;
    const seen = new Uint8Array(mask.length);
    for (let start = 0; start < mask.length; start++) {
        if (mask[start] !== LAKE || seen[start]) continue;
        const lake = [start];
        seen[start] = 1;
        for (let next = 0; next < lake.length; next++) {
            const i = lake[next];
            for (const neighbour of [i - 1, i + 1, i - width, i + width]) {
                if (mask[neighbour] !== LAKE || seen[neighbour]) continue;
                seen[neighbour] = 1;
                lake.push(neighbour);
            }
        }
        if (lake.length < minCells) for (const i of lake) mask[i] = 0;
    }
}

/** The tile's sea and lakes as { kind, rings }, points as [across, down] in shares of the tile. */
function waterAreas(bytes) {
    return featuresOf(bytes, WATER_LAYER).flatMap(({ attributes, parts }) => {
        const kind = FLAT_CLASSES[attributes.class];
        return kind ? [{ kind, rings: parts }] : [];
    });
}
