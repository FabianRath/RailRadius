// The areas the world's base map is built in (#479), from areas.txt: rectangles of zoom 6 tiles, which together hold
// every one of them once. Run, it prints for each area its name, the box to cut from the extract and the box to build
// tiles of, both as west,south,east,north, for scripts/base-tiles.sh. Usage: node areas.mjs <areas.txt>
import fs from 'node:fs';
import { pathToFileURL } from 'node:url';

export const AREA_ZOOM = 6;
const CELLS = 2 ** AREA_ZOOM;
export const MAX_LATITUDE = 85.0511;
// Beyond an area's tiles, so that what they draw from just outside is there
const EXTRACT_MARGIN_DEGREES = 0.15;
// Beyond them too, though join.mjs takes none of the tiles there: Planetiler reads each source only within this box, and
// a city has its rank from Natural Earth's point of it, which the profile looks for up to 50 km away (at the equator)
const TILE_MARGIN_DEGREES = 0.45;

/** [{ name, x0, x1, y0, y1 }] of the file's lines, the numbers inclusive; throws unless they cover the world once. */
export function readAreas(file) {
    const areas = fs.readFileSync(file, 'utf8').split('\n').map(line => line.trim())
        .filter(line => line && !line.startsWith('#'))
        .map(line => {
            const [name, ...numbers] = line.split(/\s+/);
            const [x0, x1, y0, y1] = numbers.map(Number);
            return { name, x0, x1, y0, y1 };
        });
    const owners = new Array(CELLS * CELLS);
    for (const { name, x0, x1, y0, y1 } of areas) {
        if (!(x0 >= 0 && x0 <= x1 && x1 < CELLS && y0 >= 0 && y0 <= y1 && y1 < CELLS)) {
            throw new Error(`Area ${name} is not a rectangle of zoom ${AREA_ZOOM} tiles`);
        }
        for (let x = x0; x <= x1; x++) {
            for (let y = y0; y <= y1; y++) {
                const tile = `${AREA_ZOOM}/${x}/${y}`;
                if (owners[y * CELLS + x]) throw new Error(`Tile ${tile} is in ${owners[y * CELLS + x]} and ${name}`);
                owners[y * CELLS + x] = name;
            }
        }
    }
    const missing = owners.findIndex(owner => !owner);
    if (missing >= 0) throw new Error(`No area holds tile ${AREA_ZOOM}/${missing % CELLS}/${Math.floor(missing / CELLS)}`);
    return areas;
}

const longitude = x => x / CELLS * 360 - 180;
const latitude = y => Math.atan(Math.sinh(Math.PI * (1 - 2 * y / CELLS))) * 180 / Math.PI;

/** The box to cut from the extract and the box to build tiles of, each [west, south, east, north]. */
export function boxesOf({ x0, x1, y0, y1 }) {
    const [west, east, north, south] = [longitude(x0), longitude(x1 + 1), latitude(y0), latitude(y1 + 1)];
    const clamped = ([w, s, e, n]) => [Math.max(-180, w), Math.max(-MAX_LATITUDE, s), Math.min(180, e),
        Math.min(MAX_LATITUDE, n)];
    const widened = margin => clamped([west - margin, south - margin, east + margin, north + margin]);
    return { extract: widened(EXTRACT_MARGIN_DEGREES), tiles: widened(TILE_MARGIN_DEGREES) };
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
    for (const area of readAreas(process.argv[2])) {
        const box = values => values.map(v => v.toFixed(5)).join(',');
        const { extract, tiles } = boxesOf(area);
        console.log(area.name, box(extract), box(tiles));
    }
}
