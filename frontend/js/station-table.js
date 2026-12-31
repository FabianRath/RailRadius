// The table of a region's station names by area (#481), as the server packs it (StationTablePacker): names, places,
// countries and importance, in blocks a view loads as it needs them. The hubs come as plain JSON, the other blocks
// packed. A cell's block can be unpacked alone once the hubs and the block of the next zooms have taught the coder.
import { CELL_HEIGHT_DEGREES, CELL_WIDTH_DEGREES, countryOf } from './label-grid.js';
import { Coder, hash } from './table-coder.js';

const NAME = 1, SPLIT = 2, COUNTRY = 3, IMPORTANCE = 4, COUNT = 5, LETTER = 6, NEW_COUNTRY = 7;
const TABLE_BITS = 18;
const DEGREE_M = 111320;
const STEP_M = 1.414; // a place moves by half a step's diagonal at most: 1 m
const STEP_DEGREES = STEP_M / DEGREE_M;
// The stations of so many degrees of latitude share how wide a step of longitude is
const BAND_STEPS = 40000;
const NEAR_COUNT = 8;
const SQUARE_DEGREES = 0.4;
const LONGEST_NAME = 300;
const LENGTH_BYTES = 3;

/** The cosine of degrees without Math.cos, which browsers may round differently. */
function cosine(degrees) {
    const x = degrees * 0.017453292519943295;
    let term = 1, sum = 1;
    for (let i = 1; i < 14; i++) { term *= -x * x / ((2 * i - 1) * 2 * i); sum += term; }
    return sum;
}

/** A box of the grid of places (PlaceGrid on the server): from a corner, so many degrees high and wide. */
export class Box {
    constructor([west, south, east, north]) {
        this.west = west;
        this.south = south;
        this.rows = Math.floor((north - south) / STEP_DEGREES) + 2;
        // Steps of longitude are narrowest in degrees at the equator, which the box may hold between its ends
        const narrowest = south < 0 && north > 0 ? STEP_DEGREES
            : Math.min(this.columnDegrees(0), this.columnDegrees(this.rows));
        this.columns = Math.floor((east - west) / narrowest) + 2;
    }

    columnDegrees(row) {
        return STEP_DEGREES / cosine(this.south + (Math.floor(row / BAND_STEPS) + 0.5) * BAND_STEPS * STEP_DEGREES);
    }

    placeOf({ row, column }) {
        return { latitude: this.south + row * STEP_DEGREES, longitude: this.west + column * this.columnDegrees(row) };
    }
}

export function cellBox(grid, cell) {
    const west = (grid.left + cell % grid.across) * CELL_WIDTH_DEGREES;
    const south = (grid.low + Math.floor(cell / grid.across)) * CELL_HEIGHT_DEGREES;
    return new Box([west, south, west + CELL_WIDTH_DEGREES, south + CELL_HEIGHT_DEGREES]);
}

/** The three parts of a block's content after the lengths of the first two; a cell's has two, its third is empty. */
export function partsOf(content) {
    const length = at => content[at] << 16 | content[at + 1] << 8 | content[at + 2];
    const first = 2 * LENGTH_BYTES;
    const second = first + length(0);
    const third = second + length(LENGTH_BYTES);
    if (!(third <= content.length)) throw new Error('The block of names is cut');
    return [content.subarray(first, second), content.subarray(second, third), content.subarray(third)];
}

function isLetter(letter) {
    return letter >= 0x80 || (letter >= 48 && letter <= 57) || (letter >= 65 && letter <= 90)
        || (letter >= 97 && letter <= 122);
}

/**
 * Reads count points of a box as a set (PlaceSet): the box is halved again and again, and how many are in each half
 * is told. box: { row, column, rows, columns } in steps of the grid. Adds them to out.
 */
export function readPlaces(coder, count, box, tier, out, before = 0) {
    if (count === 0) return;
    const { row, column, rows, columns } = box;
    if (rows === 1 && columns === 1) {
        for (let i = 0; i < count; i++) out.push({ row, column });
        return;
    }
    const high = rows >= columns;
    const half = Math.floor((high ? rows : columns) / 2);
    const size = Math.floor(Math.log2(Math.max(rows, columns)));
    const near = count === 1 ? 1 - coder.even(0, 2) : readSplit(coder, count, size, before, tier);
    const next = (before * 3 + (near === 0 || near === count ? 1 : 2)) % 27;
    readPlaces(coder, near, high ? { row, column, rows: half, columns } : { row, column, rows, columns: half },
        tier, out, next);
    readPlaces(coder, count - near, high ? { row: row + half, column, rows: rows - half, columns }
        : { row, column: column + half, rows, columns: columns - half }, tier, out, next);
}

/** How many of the points are in the first half. */
function readSplit(coder, count, size, before, tier) {
    const few = count < 16 ? count : 16 + Math.floor(Math.log2(count));
    const contexts = [hash(few, 0), hash(few, before), hash(few, hash(size, 1)), hash(few, hash(size, before)),
        hash(few, hash(before % 3, tier))];
    if (coder.decide(SPLIT, 1, 0, contexts)) return coder.bit(0, 0.5) ? 0 : count;
    // Digit by digit, as each half's share of the count
    let low = 1, high = count, node = 1;
    while (high - low > 1) {
        const middle = low + high >> 1;
        const below = node < 32 ? coder.decide(SPLIT, node + 1, 0, contexts) : coder.bit(0, 0.5);
        node = node * 2 + below;
        if (below) high = middle; else low = middle;
    }
    return low;
}

/** Unpacks blocks, each with what those before it taught. */
export class Table {
    constructor() {
        this.coder = new Coder(TABLE_BITS);
        // What the stations after them learn from: { letters, country, latitude, longitude }
        this.shown = [];
        this.countries = [];
        this.alphabet = null;
    }

    /** A table that goes on from here on its own. */
    branch() {
        const table = new Table();
        table.coder = this.coder.branch();
        table.shown = [...this.shown];
        table.countries = [...this.countries];
        table.alphabet = this.alphabet;
        return table;
    }

    /** Reads the letters the names use, which come by letter, each with the length of its code. */
    readAlphabet() {
        const coder = this.coder;
        const count = coder.number(LETTER, 0, [1, 1]);
        const lengths = [];
        let letterBefore = 0, lengthBefore = 0;
        for (let i = 0; i < count; i++) {
            letterBefore += coder.number(LETTER, 0, [2, 2], 1);
            lengthBefore = coder.number(LETTER, 0, [3, hash(3, lengthBefore)], 2);
            lengths.push([letterBefore, lengthBefore]);
        }
        this.alphabet = alphabetOf(lengths);
    }

    /** Numbers such as how many stations each block has. */
    readNumbers(count) {
        const read = [];
        for (let i = 0; i < count; i++) {
            read.push(this.coder.number(COUNT, 0, [Math.min(read[i - 1] ?? 0, 30), Math.min(read[i - 2] ?? 0, 30)]));
        }
        return read;
    }

    /** Learns from the stations that came as plain text, as the server did. */
    learn(stations, tier) {
        this.coder.start(null);
        stations.forEach(station => this.texts(station, station, tier));
    }

    /** The stations of a block: { name, country, importance, latitude, longitude }, the places first. */
    unpack(places, texts, count, box, tier) {
        this.coder.start(places);
        const points = [];
        readPlaces(this.coder, count, { row: 0, column: 0, rows: box.rows, columns: box.columns }, tier, points);
        this.coder.start(texts);
        return points.map(point => this.texts(box.placeOf(point), null, tier));
    }

    /** Reads or, while taught, learns the station at the place; taught: its texts then. */
    texts({ latitude, longitude }, taught, tier) {
        const near = this.nearest(latitude, longitude);
        const country = this.country(taught && (taught.country ?? 'ZZ'), near);
        const importance = this.coder.number(IMPORTANCE, taught?.importance ?? 0,
            [tier, hash(tier, this.countries.indexOf(country))]);
        const letters = this.name(taught ? lettersOf(taught.name) : [], this.countries.indexOf(country), near);
        this.shown.push({ letters, country, latitude, longitude });
        return { name: String.fromCodePoint(...letters), country: countryOf(country), importance, latitude, longitude };
    }

    country(taught, near) {
        const usual = near[0]?.country;
        const agreeing = near.filter(other => other.country === usual).length;
        const own = this.countries.indexOf(usual);
        const coder = this.coder;
        if (usual && coder.decide(COUNTRY, 1, taught === usual ? 1 : 0,
            [hash(own, agreeing), hash(near[1]?.country === usual ? 1 : 0, own), agreeing])) return usual;
        let number = taught ? this.countries.indexOf(taught) : 0;
        if (number < 0) number = this.countries.length;
        number = coder.number(NEW_COUNTRY, number, [own, 99]);
        if (number === this.countries.length) {
            const letter = at => String.fromCharCode(65 + coder.even((taught?.charCodeAt(at) ?? 65) - 65, 26));
            this.countries.push(letter(0) + letter(1));
        }
        return this.countries[number];
    }

    /** The shown stations nearest to the place, the nearest first. */
    nearest(latitude, longitude) {
        const square = degrees => Math.floor(degrees / SQUARE_DEGREES);
        const key = (up, right) => up * 4096 + right;
        this.squares ??= new Map();
        for (this.squared ??= 0; this.squared < this.shown.length; this.squared++) {
            const other = this.shown[this.squared];
            const at = key(square(other.latitude), square(other.longitude));
            if (!this.squares.has(at)) this.squares.set(at, []);
            this.squares.get(at).push(other);
        }
        const up = square(latitude), right = square(longitude);
        const narrow = cosine(latitude);
        let found = [];
        for (const reach of [1, 4, 12]) {
            found = [];
            for (let i = -reach; i <= reach; i++) {
                for (let j = -reach; j <= reach; j++) {
                    for (const other of this.squares.get(key(up + i, right + j)) ?? []) {
                        const north = other.latitude - latitude;
                        const east = (other.longitude - longitude) * narrow;
                        found.push({ other, away: north * north + east * east });
                    }
                }
            }
            if (found.length >= NEAR_COUNT) break;
        }
        return found.sort((a, b) => a.away - b.away).slice(0, NEAR_COUNT).map(({ other }) => other);
    }

    /** The name's letters, each predicted from the names nearby; text: its letters while taught. */
    name(text, country, near) {
        const out = [];
        let wordStart = 0, wordBefore = 0;
        for (;;) {
            const at = out.length;
            const a = out[at - 1] ?? 0, b = out[at - 2] ?? 0, d = out[at - 3] ?? 0, e = out[at - 4] ?? 0;
            const two = hash(a, b), three = hash(two, d), four = hash(three, e);
            let word = 0;
            for (let i = wordStart; i < at; i++) word = hash(word, out[i]);
            // The letter another name has after the same start of a word, and one more if they differ
            let guess = 0, other = 0, votes = 0;
            for (const { letters } of near) {
                const next = following(letters, out, wordStart);
                if (next < 0) continue;
                if (guess === 0) guess = next + 1;
                else if (next + 1 !== guess && other === 0) other = next + 1;
                if (next + 1 === guess) votes++;
            }
            const place = Math.min(at - wordStart, 7);
            const contexts = [hash(country, place === 0 ? 1 : 0), a, hash(country, two), two, three,
                hash(country, three), four, hash(word, country), hash(word, wordBefore),
                hash(guess, Math.min(votes, 3) * 4 + Math.min(place, 3)), hash(hash(guess, other), a),
                hash(country, Math.min(at, 24))];
            const letter = this.letter(text[at] ?? 0, contexts, guess === 0 ? place : 8 + 8 * Math.min(votes, 3) + place);
            if (letter === 0 || at > LONGEST_NAME) return out;
            out.push(letter);
            if (!isLetter(letter)) { wordBefore = word; wordStart = at + 1; }
        }
    }

    letter(taught, contexts, choice) {
        const code = this.alphabet.codes.get(taught);
        let node = 0;
        for (let i = 0; ; i++) {
            const next = this.alphabet.nodes[node][this.coder.decide(NAME, node + 1, code?.[i] ?? 0, contexts, choice)];
            if (next < 0) return this.alphabet.letters[-1 - next];
            node = next;
        }
    }
}

/** A canonical prefix code from each letter's code length: its tree, and each letter's decisions. */
function alphabetOf(lengths) {
    lengths.sort((a, b) => a[1] - b[1] || a[0] - b[0]);
    const nodes = [[null, null]];
    const codes = new Map();
    let code = 0, lengthBefore = lengths[0]?.[1] ?? 0;
    lengths.forEach(([letter, length], place) => {
        code = place === 0 ? 0 : (code + 1) * 2 ** (length - lengthBefore);
        lengthBefore = length;
        const bits = Array.from({ length }, (_, i) => Math.floor(code / 2 ** (length - 1 - i)) & 1);
        let node = 0;
        bits.forEach((bit, i) => {
            if (i === length - 1) { nodes[node][bit] = -1 - place; return; }
            if (nodes[node][bit] === null) { nodes[node][bit] = nodes.length; nodes.push([null, null]); }
            node = nodes[node][bit];
        });
        codes.set(letter, bits);
    });
    return { nodes, codes, letters: lengths.map(([letter]) => letter) };
}

function lettersOf(name) {
    return [...name].map(letter => letter.codePointAt(0));
}

/** The letter after the same start of a word in another name, 0 at its end, -1 without one. */
function following(letters, out, wordStart) {
    const length = out.length - wordStart;
    for (let from = 0; from < letters.length; from++) {
        if (from > 0 && isLetter(letters[from - 1])) continue;
        let i = 0;
        while (i < length && letters[from + i] === out[wordStart + i]) i++;
        if (i === length) return letters[from + length] ?? 0;
    }
    return -1;
}
