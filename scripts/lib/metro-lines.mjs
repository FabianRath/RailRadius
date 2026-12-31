// Turns a network's lines to multiples of 45 degrees with few bends, as on a metro map (#490). In rounds, each link is
// given the direction that its stretch of line runs in, rounded to an eighth of a circle, and the stations are moved to
// where the links fit these directions best (`metro-fit.mjs`). Lengths are in links.
import { linkEnds } from './link-ends.mjs';
import { fitToDirections } from './metro-fit.mjs';

const EIGHTH = Math.PI / 4;
const ROUNDS = 100;
// How many rounds the lines go on over junctions in the same way, so that they settle in between
const ROUNDS_PER_PAIRING = 10;
// How often a link takes on its neighbours' direction: the higher, the longer the straight stretches
const SMOOTHING = 12;
// How far past the border to the next eighth a line must turn to change, in eighths: else it flickers between two
const CHANGE_MARGIN = 0.12;
// Over a junction a line goes on in the link opposite, unless that turns off by more than 60 degrees
const MAX_COSINE_OPPOSITE = -0.5;
// A link's length follows the one it has, drawn towards 1 and within these bounds
const LENGTH_KEPT = 0.7;
const SHORTEST = 0.7;
const LONGEST = 2.5;
// How firmly a station is held where it was, less with every round: directions count more than places
const HOLD = 0.001;
const HOLD_LOST = 0.7;

/** Moves the stations at `x`, `y`, which are linked by `edges`. */
export function straightenLines(edges, x, y) {
    const network = { edges, x, y, ends: linkEnds(x.length, edges) };
    const home = { x: x.slice(), y: y.slice() };
    const eighths = new Int8Array(edges.length / 2).fill(-1);
    let continuations;
    for (let round = 0; round < ROUNDS; round++) {
        if (round % ROUNDS_PER_PAIRING === 0) continuations = continuationsOf(network);
        roundDirections(eighths, smoothedDirections(network, continuations));
        spreadJunctions(network, eighths);
        const angles = Float64Array.from(eighths, eighth => eighth * EIGHTH);
        const hold = HOLD * (1 - HOLD_LOST * round / ROUNDS);
        fitToDirections(network, angles, wantedLengths(network, angles), home, hold);
    }
}

/** For each link end the end of the link that the line goes on in, -1 where it stops; straight ones pair up first. */
function continuationsOf({ edges, x, y, ends }) {
    const continuations = new Int32Array(edges.length).fill(-1);
    ends.forEach((nodeEnds, node) => {
        const directions = nodeEnds.map(end => unit(x[edges[end ^ 1]] - x[node], y[edges[end ^ 1]] - y[node]));
        const pairs = nodeEnds.flatMap((a, i) => nodeEnds.slice(i + 1).map((b, j) => {
            const [from, to] = [directions[i], directions[i + 1 + j]];
            return { a, b, cosine: from.x * to.x + from.y * to.y };
        }));
        for (const { a, b, cosine } of pairs.sort((p, q) => p.cosine - q.cosine)) {
            if (continuations[a] >= 0 || continuations[b] >= 0) continue;
            if (pairs.length > 1 && cosine > MAX_COSINE_OPPOSITE) continue;
            continuations[a] = b;
            continuations[b] = a;
        }
    });
    return continuations;
}

function unit(x, y) {
    const length = Math.sqrt(x * x + y * y) || 1;
    return { x: x / length, y: y / length };
}

/** Each link's direction from its first station to its second, evened out with the links that its line goes on in. */
function smoothedDirections({ edges, x, y }, continuations) {
    let directions = Array.from({ length: edges.length / 2 },
        (_, link) => unit(x[edges[2 * link + 1]] - x[edges[2 * link]], y[edges[2 * link + 1]] - y[edges[2 * link]]));
    for (let pass = 0; pass < SMOOTHING; pass++) {
        directions = directions.map((direction, link) => {
            let sumX = 2 * direction.x;
            let sumY = 2 * direction.y;
            for (const end of [2 * link, 2 * link + 1]) {
                const next = continuations[end];
                if (next < 0) continue;
                // Two links that meet with their first stations, or their second ones, are given in opposite directions
                const sign = (next ^ end) & 1 ? 1 : -1;
                sumX += sign * directions[next >> 1].x;
                sumY += sign * directions[next >> 1].y;
            }
            return unit(sumX, sumY);
        });
    }
    return directions;
}

function roundDirections(eighths, directions) {
    directions.forEach(({ x, y }, link) => {
        const turn = Math.atan2(y, x) / EIGHTH;
        const kept = eighths[link] >= 0 && Math.abs(eighthsBetween(eighths[link], turn)) < 0.5 + CHANGE_MARGIN;
        if (!kept) eighths[link] = (Math.round(turn) + 8) % 8;
    });
}

/** How far `to` is turned from `from`, both in eighths of a circle: from -4 to 4. */
function eighthsBetween(from, to) {
    return ((to - from) % 8 + 12) % 8 - 4;
}

/** Gives the links of a station different directions: the one that fits its own worse takes the next free one. */
function spreadJunctions({ edges, x, y, ends }, eighths) {
    ends.forEach((nodeEnds, node) => {
        if (nodeEnds.length > 8) return;
        const taken = new Set();
        const outwards = nodeEnds.map(end => {
            const eighth = (eighths[end >> 1] + 4 * (end & 1)) % 8;
            const turn = Math.atan2(y[edges[end ^ 1]] - y[node], x[edges[end ^ 1]] - x[node]) / EIGHTH;
            return { end, eighth, off: eighthsBetween(eighth, turn) };
        });
        outwards.sort((a, b) => Math.abs(a.off) - Math.abs(b.off) || a.end - b.end);
        for (const { end, eighth, off } of outwards) {
            const side = off < 0 ? -1 : 1;
            const free = [0, side, -side, 2 * side, -2 * side, 3 * side, -3 * side, 4]
                .map(step => (eighth + step + 8) % 8).find(choice => !taken.has(choice));
            taken.add(free);
            eighths[end >> 1] = (free + 4 * (end & 1)) % 8;
        }
    });
}

function wantedLengths({ edges, x, y }, angles) {
    return angles.map((angle, link) => {
        const [from, to] = [edges[2 * link], edges[2 * link + 1]];
        const along = (x[to] - x[from]) * Math.cos(angle) + (y[to] - y[from]) * Math.sin(angle);
        return Math.min(LONGEST, Math.max(SHORTEST, LENGTH_KEPT * along + 1 - LENGTH_KEPT));
    });
}
