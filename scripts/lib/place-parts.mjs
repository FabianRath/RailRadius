// Puts the separate parts of a network next to each other (#490), largest first: each beside the station that lies
// nearest to it on the map or, over sea, in its compass direction. Parts may reach into each other's bays, but keep a
// gap. Lengths are in links.
import { boxOf } from '../../frontend/js/network-embedding.js';
import { distanceKm } from '../../frontend/js/region-rules.js';

// Whether a place is free is looked up on a grid of cells this wide
const CELL = 2;
const GAP_CELLS = 5;
// More rows of cells than any picture has, so that each cell has a number of its own
const ROWS = 1e6;
const NEAR_KM = 600;
const RADIANS = Math.PI / 180;
// Over sea a part may lie this far off its direction where that keeps the whole smaller on a screen of this shape; a
// turn by one radian counts as much as a picture 15 % larger
const TURNS = [0, 10, -10, 20, -20, 30, -30, 40, -40, 50, -50, 60, -60].map(degrees => degrees * RADIANS);
const TURN_COST = 0.15;
const ASPECT = 1.6;

/** Moves the parts ({ nodes, links }, the links numbering the nodes by their place in `nodes`) at `x`, `y`. */
export function placeParts(parts, coordinates, x, y) {
    const placed = [];
    const taken = new Set();
    const picture = { placed, taken, coordinates, x, y };
    for (const { nodes, links } of parts) {
        const middle = middleOf(nodes.map(node => coordinates[node]));
        const part = { nodes, middle, cells: cellsOf(nodes, links, x, y) };
        if (placed.length > 0) {
            const [dx, dy] = shiftBeside(part, picture);
            for (const node of nodes) {
                x[node] += dx;
                y[node] += dy;
            }
            part.cells = shifted(part.cells, dx, dy);
        }
        for (const [column, row] of part.cells) takeAround(taken, column, row);
        placed.push(part);
    }
}

/** The cells ([column, row]) that the part's links run through. */
function cellsOf(nodes, links, x, y) {
    const cells = new Map();
    const add = (atX, atY) => {
        const [column, row] = [Math.floor(atX / CELL), Math.floor(atY / CELL)];
        cells.set(keyOf(column, row), [column, row]);
    };
    for (const node of nodes) add(x[node], y[node]);
    for (let link = 0; link < links.length; link += 2) {
        const [from, to] = [nodes[links[link]], nodes[links[link + 1]]];
        const [dx, dy] = [x[to] - x[from], y[to] - y[from]];
        const steps = Math.ceil(Math.hypot(dx, dy) / CELL);
        for (let step = 1; step < steps; step++) add(x[from] + dx * step / steps, y[from] + dy * step / steps);
    }
    return [...cells.values()];
}

function keyOf(column, row) {
    return column * ROWS + row;
}

function shifted(cells, dx, dy) {
    return cells.map(([column, row]) => [column + dx / CELL, row + dy / CELL]);
}

function takeAround(taken, column, row) {
    for (let right = -GAP_CELLS; right <= GAP_CELLS; right++) {
        for (let down = -GAP_CELLS; down <= GAP_CELLS; down++) taken.add(keyOf(column + right, row + down));
    }
}

/** The middle of the places that are known, null for none. */
export function middleOf(places) {
    const known = places.filter(place => place);
    if (known.length === 0) return null;
    const mean = key => known.reduce((sum, place) => sum + place[key], 0) / known.length;
    return { latitude: mean('latitude'), longitude: mean('longitude') };
}

/** How far to move the part, in whole cells. */
function shiftBeside({ nodes, cells, middle }, { placed, taken, coordinates, x, y }) {
    const isFree = ([dx, dy]) => shifted(cells, dx, dy).every(([column, row]) => !taken.has(keyOf(column, row)));
    const box = boxOf(nodes, x, y);
    const all = boxOf(placed.flatMap(part => part.nodes), x, y);
    const towards = (atX, atY) => [atX - centreOf(box).x, atY - centreOf(box).y];
    const nearest = middle && nearestStation(middle, placed, coordinates);
    if (!nearest) return placesAround(...towards(centreOf(all).x, all.maxY)).find(isFree);
    if (nearest.km < NEAR_KM) return placesAround(...towards(x[nearest.node], y[nearest.node])).find(isFree);
    const host = centreOf(boxOf(nearest.part.nodes, x, y));
    const direction = compassAngle(nearest.part.middle, middle);
    const choices = TURNS.map(turn => {
        const shift = placesAlong(...towards(host.x, host.y), direction + turn).find(isFree);
        return { shift, cost: pictureSize(all, box, shift) * (1 + TURN_COST * Math.abs(turn)) };
    });
    return choices.reduce((best, choice) => choice.cost < best.cost ? choice : best).shift;
}

function centreOf({ minX, minY, maxX, maxY }) {
    return { x: (minX + maxX) / 2, y: (minY + maxY) / 2 };
}

/** The placed station nearest to a place on the map ({ node, part, km }), null if none has coordinates. */
function nearestStation(place, placed, coordinates) {
    let nearest = null;
    for (const part of placed) {
        for (const node of part.nodes) {
            if (!coordinates[node]) continue;
            const km = distanceKm(coordinates[node], place);
            if (!nearest || km < nearest.km) nearest = { node, part, km };
        }
    }
    return nearest;
}

/** The direction from one place to another in the picture, where north is up and y grows downwards. */
function compassAngle(from, to) {
    const eastPerDegree = Math.cos((from.latitude + to.latitude) / 2 * RADIANS);
    return Math.atan2(from.latitude - to.latitude, (to.longitude - from.longitude) * eastPerDegree);
}

/** Shifts by whole cells, further and further from (dx, dy) all around. */
function* placesAround(dx, dy) {
    yield wholeCells(dx, dy);
    for (let distance = 1; ; distance++) {
        for (let place = 0; place < 8 * distance; place++) {
            const angle = Math.PI / 4 * place / distance;
            yield wholeCells(dx + distance * CELL * Math.cos(angle), dy + distance * CELL * Math.sin(angle));
        }
    }
}

/** Shifts by whole cells, further and further from (dx, dy) in one direction. */
function* placesAlong(dx, dy, angle) {
    for (let distance = 0; ; distance++) {
        yield wholeCells(dx + distance * CELL * Math.cos(angle), dy + distance * CELL * Math.sin(angle));
    }
}

function wholeCells(dx, dy) {
    return [Math.round(dx / CELL) * CELL, Math.round(dy / CELL) * CELL];
}

/** How high a screen of ASPECT must be for the picture with the part shifted there. */
function pictureSize(all, box, [dx, dy]) {
    const width = Math.max(all.maxX, box.maxX + dx) - Math.min(all.minX, box.minX + dx);
    const height = Math.max(all.maxY, box.maxY + dy) - Math.min(all.minY, box.minY + dy);
    return Math.max(width / ASPECT, height);
}
