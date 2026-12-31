// Moves a metro map's stations to where its links fit the directions chosen for them best (#490): least squares over
// all x and y at once, by conjugate gradients. Lengths are in links.

// A link's length counts little against its direction, so that lines stretch rather than bend
const LENGTH_WEIGHT = 0.08;
// Stations that are not linked and closer than this are pushed apart
const SEPARATION = 0.8;
const SEPARATION_WEIGHT = 0.5;
// More rows of cells than any picture has, so that each cell has a number of its own
const ROWS = 1e6;
const MAX_STEPS = 200;
// How much of the error may be left, squared
const TOLERANCE = 1e-8;

/** `angles` and `lengths` are what each link should have, `home` ({ x, y }) where `hold` draws each station back to. */
export function fitToDirections(network, angles, lengths, home, hold) {
    const { x, y, edges } = network;
    const system = {
        count: x.length, edges, hold, pairs: closePairs(network),
        cos: angles.map(Math.cos), sin: angles.map(Math.sin),
    };
    const places = joined(x, y);
    const error = wantedForces(system, lengths, joined(home.x, home.y));
    const now = forces(system, places);
    for (let index = 0; index < error.length; index++) error[index] -= now[index];
    solve(system, places, error);
    x.set(places.subarray(0, x.length));
    y.set(places.subarray(x.length));
}

function joined(x, y) {
    const both = new Float64Array(2 * x.length);
    both.set(x);
    both.set(y, x.length);
    return both;
}

/** Conjugate gradients: moves `places` until the forces leave next to no `error`. */
function solve(system, places, error) {
    const direction = error.slice();
    let squared = dot(error, error);
    const enough = squared * TOLERANCE;
    for (let step = 0; step < MAX_STEPS && squared > enough; step++) {
        const change = forces(system, direction);
        const distance = squared / dot(direction, change);
        for (let index = 0; index < places.length; index++) {
            places[index] += distance * direction[index];
            error[index] -= distance * change[index];
        }
        const left = dot(error, error);
        for (let index = 0; index < places.length; index++) {
            direction[index] = error[index] + left / squared * direction[index];
        }
        squared = left;
    }
}

function dot(a, b) {
    let sum = 0;
    for (let index = 0; index < a.length; index++) sum += a[index] * b[index];
    return sum;
}

/** What draws on each station with the stations at `places` (all x, then all y): the system's matrix times `places`. */
function forces({ count, edges, cos, sin, hold, pairs }, places) {
    const result = new Float64Array(places.length);
    for (let index = 0; index < places.length; index++) result[index] = hold * places[index];
    for (let link = 0; link < cos.length; link++) {
        const from = edges[2 * link];
        const to = edges[2 * link + 1];
        const dx = places[to] - places[from];
        const dy = places[count + to] - places[count + from];
        const along = LENGTH_WEIGHT * (dx * cos[link] + dy * sin[link]);
        const across = dy * cos[link] - dx * sin[link];
        addBetween(result, count, from, to, along * cos[link] - across * sin[link],
            along * sin[link] + across * cos[link]);
    }
    for (const { a, b } of pairs) {
        addBetween(result, count, a, b, SEPARATION_WEIGHT * (places[b] - places[a]),
            SEPARATION_WEIGHT * (places[count + b] - places[count + a]));
    }
    return result;
}

/** What the forces are where every wish is met. */
function wantedForces({ count, edges, cos, sin, hold, pairs }, lengths, home) {
    const result = home.map(place => hold * place);
    for (let link = 0; link < cos.length; link++) {
        const along = LENGTH_WEIGHT * lengths[link];
        addBetween(result, count, edges[2 * link], edges[2 * link + 1], along * cos[link], along * sin[link]);
    }
    for (const { a, b, dx, dy } of pairs) {
        addBetween(result, count, a, b, SEPARATION_WEIGHT * dx, SEPARATION_WEIGHT * dy);
    }
    return result;
}

function addBetween(result, count, from, to, fx, fy) {
    result[from] -= fx;
    result[to] += fx;
    result[count + from] -= fy;
    result[count + to] += fy;
}

/** The stations `a` and `b` that are too close, with the offset from one to the other that is enough. */
function closePairs({ x, y, edges, ends }) {
    const cells = new Map();
    const pairs = [];
    const keyOf = (column, row) => column * ROWS + row;
    for (let b = 0; b < x.length; b++) {
        const column = Math.floor(x[b] / SEPARATION);
        const row = Math.floor(y[b] / SEPARATION);
        for (let cell = 0; cell < 9; cell++) {
            for (const a of cells.get(keyOf(column + cell % 3 - 1, row + Math.floor(cell / 3) - 1)) ?? []) {
                // Two at the same place part to the left and right
                const dx = x[b] - x[a] || Number.EPSILON;
                const dy = y[b] - y[a];
                const distance = Math.sqrt(dx * dx + dy * dy);
                if (distance >= SEPARATION || ends[b].some(end => edges[end ^ 1] === a)) continue;
                pairs.push({ a, b, dx: dx / distance * SEPARATION, dy: dy / distance * SEPARATION });
            }
        }
        const key = keyOf(column, row);
        if (cells.has(key)) cells.get(key).push(b);
        else cells.set(key, [b]);
    }
    return pairs;
}
