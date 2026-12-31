// Unpacks a server's answer whose stations are numbers of the names files (NumberedAnswer on the server): the
// stations of one event after another, block by block, with their places unless the page has them, their minutes and
// how often they are reached.
import { cellOfBlock, FIRST_CELL_BLOCK, gridOf, HUB_BLOCK } from './label-grid.js';
import { Box, cellBox, readPlaces } from './station-table.js';
import { Coder, hash } from './table-coder.js';

const FREQUENCY = 0, BLOCK = 1, COUNT = 3, YES_OR_NO = 4, FOUND = 5, MINUTES = 6, STEP = 7;
// The weights' sets of the three numbers of a frequency, which share a kind
const DAYS = 0, DEPARTURES = 1, COVERED_DAYS = 2;
// Keep the contexts of what predicts departures apart
const SAME_DAYS = 3, EXPECTED = 4, EXPECTED_DAYS = 5;
const TABLE_BITS = 16;

const log2 = number => 31 - Math.clz32(number);
// A count with its two digits after the first, as a context: the counts near it predict alike
const rough = count => count < 4 ? count : log2(count) << 2 | count >> log2(count) - 2 & 3;

export class NumberedAnswer {
    /**
     * bounds: the region's; places: number -> { latitude, longitude }, which it fills; known: the blocks the server was
     * told are all in it, to which it adds those it brings; timed: whether the answer has minutes.
     */
    constructor({ bounds, places, known, timed }) {
        Object.assign(this, { bounds, places, known, timed });
        this.grid = gridOf(bounds);
        this.coder = new Coder(TABLE_BITS);
        this.blocks = new Map();
        this.minutes = new Map();
        this.told = new Set();
    }

    /**
     * The stations of an event's bytes, unsealed, as the browser engine finds them: { number, latitude, longitude,
     * transfers, totalDurationMinutes, … }. Events must come in their order; after one fails, so do all later ones.
     */
    read(bytes, transfers) {
        if (this.failed) throw new Error('An event before this one could not be read');
        this.failed = true;
        const coder = this.coder;
        coder.start(bytes);
        const [anyEstimated, anyUntimed, counted, endsEarly] = [0, 0, 0, 0].map(() =>
            coder.decide(YES_OR_NO, 1, 0, [1, 1]));
        const stations = [];
        this.endBefore = 0;
        for (let block = -1, gap; (gap = coder.number(BLOCK, 0, [0, 0])) > 0;) {
            block += gap;
            stations.push(...this.block(block, transfers));
        }
        if (anyEstimated) this.flags(stations, 'estimatedOnly');
        if (anyUntimed) this.flags(stations, 'untimed');
        if (counted) this.frequencies(stations, transfers, endsEarly);
        this.failed = false;
        return stations;
    }

    flags(stations, name) {
        let before = 0;
        for (const station of stations) {
            const own = this.coder.decide(YES_OR_NO, 2, 0, [before, before & 1]);
            before = before << 1 & 7 | own;
            if (own) station[name] = true;
        }
    }

    block(block, transfers) {
        const coder = this.coder;
        if (!this.blocks.has(block)) {
            const size = coder.number(COUNT, 0, [0, 0]);
            this.blocks.set(block, { size, first: this.endBefore + coder.number(COUNT, 0, [2, 2]) });
        }
        const { size, first } = this.blocks.get(block);
        this.endBefore = first + size;
        if (!this.known.has(block) && coder.decide(YES_OR_NO, 3, 0, [2, 2])) {
            this.placesOf(block, Array.from({ length: size }, (_, i) => first + i), 0);
            this.known.add(block);
        }
        const numbers = this.which(first, size, transfers);
        if (!this.known.has(block)) this.placesOf(block, numbers, 1);
        const minutes = this.timed ? this.readMinutes(first, transfers, numbers) : [];
        return numbers.map((number, i) => {
            const place = this.places.get(number);
            if (!place) throw new Error(`No place for station ${number}`);
            return { number, latitude: place.latitude, longitude: place.longitude, transfers,
                totalDurationMinutes: minutes[i] };
        });
    }

    which(first, size, transfers) {
        const coder = this.coder;
        let left = coder.number(COUNT, 0, [1 + log2(size), 1]);
        let open = 0;
        for (let number = first; number < first + size; number++) if (!this.told.has(number)) open++;
        const share = Math.round(left / open * 8);
        const toldBefore = number => number < first ? 2 : this.told.has(number) ? 1 : 0;
        const numbers = [];
        let run = 0;
        for (let number = first; left > 0 && number < first + size; number++) {
            if (this.told.has(number)) continue;
            let own = 1;
            if (left < open) {
                const around = 3 * toldBefore(number - 1) + toldBefore(number - 2);
                own = coder.decide(FOUND, 1, 0,
                    [hash(share, transfers), hash(share, around), hash(run, 1), hash(around, transfers)]);
            }
            run = (run << 1 | own) & 7;
            open--;
            if (!own) continue;
            left--;
            numbers.push(number);
        }
        numbers.forEach(number => this.told.add(number));
        return numbers;
    }

    readMinutes(first, transfers, numbers) {
        const coder = this.coder;
        let before = -1, second = -1;
        return numbers.map(number => {
            const base = number > first && this.minutes.has(number - 1) ? this.minutes.get(number - 1) : before;
            let own;
            if (base < 0) {
                own = coder.number(MINUTES, 0, [transfers, 1]);
            } else {
                const apart = second < 0 ? 0 : Math.abs(base - second);
                const step = coder.number(STEP, 0,
                    [hash(transfers, 0), hash(log2(base + 1), transfers), hash(log2(apart + 1), 1)]);
                own = base + (step & 1 ? -(step + 1 >> 1) : step >> 1);
            }
            second = before;
            before = own;
            this.minutes.set(number, own);
            return own;
        });
    }

    /** days, departures and coveredDays (#421), as the stream's arrays of these names hold them. */
    frequencies(stations, transfers, endsEarly) {
        const coder = this.coder;
        let days = 0, departures = 0, covered = 0;
        for (const station of stations) {
            station.days = coder.number(FREQUENCY, 0, [hash(days, DAYS), hash(transfers, DAYS)], DAYS);
            station.departures = this.departures(station.days, days, departures);
            ({ days, departures } = station);
            if (!endsEarly) continue;
            covered = coder.number(FREQUENCY, 0, [hash(covered, COVERED_DAYS)], COVERED_DAYS);
            station.coveredDays = covered;
        }
    }

    /** Above all as many a day as at the station before. */
    departures(days, daysBefore, departuresBefore) {
        const coder = this.coder;
        const expected = daysBefore === 0 ? 0
            : Math.floor((2 * departuresBefore * days + daysBefore) / (2 * daysBefore));
        const asExpected = coder.decide(FREQUENCY, 0, 0,
            [hash(days === daysBefore ? 1 : 0, SAME_DAYS), hash(rough(expected), EXPECTED)], DEPARTURES);
        if (asExpected) return expected;
        return coder.number(FREQUENCY, 0, [hash(rough(expected), DEPARTURES), hash(days, EXPECTED_DAYS)], DEPARTURES);
    }

    /** The places of the block's stations with these numbers, which come in their order; the hubs' one by one. */
    placesOf(block, numbers, tier) {
        const box = block < FIRST_CELL_BLOCK ? new Box(this.bounds)
            : cellBox(this.grid, cellOfBlock(block).cell);
        let points = [];
        if (block === HUB_BLOCK) {
            points = numbers.map(() => ({ row: this.coder.even(0, box.rows), column: this.coder.even(0, box.columns) }));
        } else {
            readPlaces(this.coder, numbers.length, { row: 0, column: 0, rows: box.rows, columns: box.columns }, tier,
                points);
        }
        numbers.forEach((number, i) => this.places.set(number, box.placeOf(points[i])));
    }
}
