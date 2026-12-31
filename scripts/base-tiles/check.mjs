// Looks for holes in a base map file (#479): the pages take a tile that is missing within the file's zoom levels for
// empty land. Such a tile must not be sea. Each tile's sea is told from the tile above it, which holds the same ground
// one zoom level coarser: where half of a missing tile's quarter is water there, it is a hole. As that tile is checked
// against its own parent, down from the one tile of zoom 0, a whole sea that is missing is found at any level.
import zlib from 'node:zlib';
import { featuresOf } from '../lib/mvt.mjs';
import { tileOf, zoomStart } from './pmtiles.mjs';

const SEA_LAYER = 'water';
const HOLE_SHARE = 0.5;
// A quarter is looked at in this many points a side
const SAMPLES = 8;
const CACHED_TILES = 4096;
const NAMED_HOLES = 20;

/**
 * { count, first: ['z/x/y', ...] } of the holes. bounds (west, south, east, north), for a file of a part of the world:
 * only the tiles that reach into them count, which are those that Planetiler builds.
 */
export function findHoles(archive, maxZoom, bounds) {
    const holes = { count: 0, first: [] };
    const water = new Map();
    const has = id => archive.find(id) !== null;

    function hole(id) {
        const [z, x, y] = tileOf(id);
        if (bounds && !reachesInto(bounds, z, x, y)) return;
        holes.count++;
        if (holes.first.length < NAMED_HOLES) holes.first.push(`${z}/${x}/${y}`);
    }

    function waterOf(id) {
        let areas = water.get(id);
        if (!areas) {
            const bytes = zlib.brotliDecompressSync(archive.read(archive.find(id)));
            areas = featuresOf(bytes, SEA_LAYER).map(feature => feature.parts);
            if (water.size >= CACHED_TILES) water.delete(water.keys().next().value);
            water.set(id, areas);
        }
        return areas;
    }

    // The share of the water of tile `id` in the quarter that its child `child` covers
    function waterShare(id, child) {
        const areas = waterOf(id);
        if (!areas.length) return 0;
        const [, x, y] = tileOf(child);
        let wet = 0;
        for (let i = 0; i < SAMPLES; i++) {
            for (let j = 0; j < SAMPLES; j++) {
                const across = (x % 2 + (i + 0.5) / SAMPLES) / 2;
                const down = (y % 2 + (j + 0.5) / SAMPLES) / 2;
                if (areas.some(rings => inside(rings, across, down))) wet++;
            }
        }
        return wet / SAMPLES ** 2;
    }

    const idOf = (zoom, index) => zoomStart(zoom) + index;

    // Tile `index` of zoom `zoom` is there, and everything `levels` below it is missing
    function below(zoom, index, levels) {
        for (let quarter = 0; quarter < 4; quarter++) {
            const child = idOf(zoom + 1, 4 * index + quarter);
            const share = waterShare(idOf(zoom, index), child);
            if (share === 0) continue;
            if (levels === 1) {
                if (share >= HOLE_SHARE) hole(child);
            } else if (has(child)) {
                below(zoom + 1, 4 * index + quarter, levels - 1);
            }
        }
    }

    // The 4^levels tiles of this zoom from `index` on are missing: all that lie below one tile `levels` higher up
    function missing(zoom, index, levels) {
        if (zoom === 0) return hole(0);
        if (levels === 0) {
            const parent = idOf(zoom - 1, Math.floor(index / 4));
            if (has(parent) && waterShare(parent, idOf(zoom, index)) >= HOLE_SHARE) hole(idOf(zoom, index));
        } else if (has(idOf(zoom - levels, index / 4 ** levels))) {
            // Where that tile is missing too, it has been looked at as a gap of its own zoom
            below(zoom - levels, index / 4 ** levels, levels);
        }
    }

    function gap(from, to) {
        for (let zoom = 0; zoom <= maxZoom; zoom++) {
            let index = Math.max(0, from - zoomStart(zoom));
            const end = Math.min(4 ** zoom, to - zoomStart(zoom));
            while (index < end) {
                let levels = 0;
                while (levels < zoom && index % 4 ** (levels + 1) === 0 && index + 4 ** (levels + 1) <= end) levels++;
                missing(zoom, index, levels);
                index += 4 ** levels;
            }
        }
    }

    let expected = 0;
    for (const { id, run } of archive.entries(0, zoomStart(maxZoom + 1))) {
        if (id > expected) gap(expected, id);
        expected = id + run;
    }
    if (expected < zoomStart(maxZoom + 1)) gap(expected, zoomStart(maxZoom + 1));
    return holes;
}

/** Even-odd, so that an island's ring makes it dry. */
function inside(rings, across, down) {
    let odd = false;
    for (const ring of rings) {
        for (let i = 0, j = ring.length - 1; i < ring.length; j = i++) {
            const [x1, y1] = ring[i];
            const [x2, y2] = ring[j];
            if (y1 > down !== y2 > down && across < x1 + (x2 - x1) * (down - y1) / (y2 - y1)) odd = !odd;
        }
    }
    return odd;
}

function reachesInto([west, south, east, north], z, x, y) {
    const longitude = column => column / 2 ** z * 360 - 180;
    const latitude = row => Math.atan(Math.sinh(Math.PI * (1 - 2 * row / 2 ** z))) * 180 / Math.PI;
    return longitude(x) < east && longitude(x + 1) > west && latitude(y) > south && latitude(y + 1) < north;
}
