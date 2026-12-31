// How a region's station names are split into blocks (#481), as the server builds them (RegionNames): block 0 the
// hubs, block 1 the stations of the next zooms, then two per cell of a grid, 4 degrees wide and 2.5 high.

export const CELL_WIDTH_DEGREES = 4;
export const CELL_HEIGHT_DEGREES = 2.5;
export const HUB_BLOCK = 0;
export const NEXT_BLOCK = 1;
export const FIRST_CELL_BLOCK = 2;
// The zoom from which the map needs each of a cell's two blocks, which also names its file
export const CELL_ZOOMS = [8, 10];
// What stands for the country of a station without one
const NO_COUNTRY = 'ZZ';

/** The grid of cells over a region's bounds [west, south, east, north]: west and south in cells, so many across and up. */
export function gridOf([west, south, east, north]) {
    const left = Math.floor(west / CELL_WIDTH_DEGREES), low = Math.floor(south / CELL_HEIGHT_DEGREES);
    return { left, low, across: Math.floor(east / CELL_WIDTH_DEGREES) - left + 1,
        up: Math.floor(north / CELL_HEIGHT_DEGREES) - low + 1 };
}

/** The cells a view's bounds ([[west, south], [east, north]]) touch, also where it shows the world again beside itself. */
export function cellsInView(grid, [[west, south], [east, north]]) {
    const cells = [];
    for (const shift of [-360, 0, 360]) {
        const view = gridOf([west + shift, south, east + shift, north]);
        const top = Math.min(view.low + view.up - grid.low, grid.up);
        const right = Math.min(view.left + view.across - grid.left, grid.across);
        for (let up = Math.max(view.low - grid.low, 0); up < top; up++) {
            for (let across = Math.max(view.left - grid.left, 0); across < right; across++) {
                cells.push(up * grid.across + across);
            }
        }
    }
    return cells;
}

export function blockOfCell(cell, half) {
    return FIRST_CELL_BLOCK + 2 * cell + half;
}

/** The cell of a cell's block, and which of its two halves it is. */
export function cellOfBlock(block) {
    const at = block - FIRST_CELL_BLOCK;
    return { cell: at >> 1, half: at & 1 };
}

/** The file of a cell's block in its region's folder. */
export function cellFile(block) {
    const { cell, half } = cellOfBlock(block);
    return `${cell}-${CELL_ZOOMS[half]}.bin`;
}

/** The block that holds the station with this number; firstNumbers: each block's first, and the end. */
export function blockOfNumber(firstNumbers, number) {
    return firstNumbers.findIndex(first => number < first) - 1;
}

export function countryOf(code) {
    return code === NO_COUNTRY ? null : code;
}

/**
 * The stations of a region's hubs file ({ bounds, names: one per line, countries: two letters each, importance,
 * latitudes, longitudes }), numbered from 0. A region without a hub has empty names: no line, not one empty line. Throws
 * for a file whose columns don't fit each other, as the other blocks would be unpacked wrong after it.
 */
export function hubsOf({ bounds, names, countries, importance, latitudes, longitudes }) {
    const lines = names === '' ? [] : names.split('\n');
    const count = lines.length;
    if (bounds?.length !== 4 || countries?.length !== 2 * count
        || [importance, latitudes, longitudes].some(column => column?.length !== count)) {
        throw new Error('The hubs file is damaged');
    }
    return lines.map((name, number) => ({ number, name, country: countryOf(countries.slice(2 * number, 2 * number + 2)),
        importance: importance[number], latitude: latitudes[number], longitude: longitudes[number] }));
}
