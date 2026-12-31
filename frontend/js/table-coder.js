// Unpacks numbers the server packed (NumberCoder, with which it must compute the same doubles): each is a few yes/no
// decisions, each predicted from what followed the same contexts before. Doubles and 32-bit integers only and no
// function the standard leaves approximated (Math.exp, Math.log2, **, …), so that every browser computes alike.
const LIMIT = 11;
const STEPS = 4096;
const CRC_BYTES = 4;

function exp(x) {
    let term = 1, sum = 1;
    const part = x / 1024;
    for (let i = 1; i < 12; i++) { term *= part / i; sum += term; }
    for (let i = 0; i < 10; i++) sum *= sum;
    return sum;
}

const squashed = Float64Array.from({ length: STEPS + 1 }, (_, i) => 1 / (1 + exp(-(i / STEPS * 2 - 1) * LIMIT)));
const stretched = new Float64Array(STEPS);
for (let i = 0, at = 0; i < STEPS; i++) {
    // The inverse of the table above
    while (at < STEPS && squashed[at + 1] < (i + 0.5) / STEPS) at++;
    stretched[i] = (at / STEPS * 2 - 1) * LIMIT;
}

function squash(x) {
    return squashed[Math.round((Math.min(Math.max(x, -LIMIT), LIMIT) / LIMIT + 1) * (STEPS / 2))];
}

const rate = Float64Array.from({ length: 256 }, (_, times) => 1 / (times + 1.6));
const sure = Float64Array.from({ length: 256 }, (_, times) => 4 * times / (times + 1.5));
const crcTable = Uint32Array.from({ length: 256 }, (_, byte) => {
    let value = byte;
    for (let i = 0; i < 8; i++) value = value & 1 ? 0xEDB88320 ^ value >>> 1 : value >>> 1;
    return value;
});

/**
 * The content of a packed file or answer, without the CRC-32 behind it; throws if it was damaged or cut, as unpacking
 * it would give other names rather than fail.
 */
export function unsealed(bytes) {
    const end = bytes.length - CRC_BYTES;
    let crc = 0xFFFFFFFF;
    for (let i = 0; i < end; i++) crc = crcTable[(crc ^ bytes[i]) & 255] ^ crc >>> 8;
    let sealed = 0;
    for (let i = end; i < bytes.length; i++) sealed = sealed * 256 + bytes[i];
    if (end < 0 || (crc ^ 0xFFFFFFFF) >>> 0 !== sealed) throw new Error('The packed data is damaged or cut');
    return bytes.subarray(0, end);
}

/** How often a number of 1 or more can be halved, rounded down; Math.log2 may be off by a little. */
export const log2 = number => 31 - Math.clz32(number);

export function hash(a, b) {
    const mixed = Math.imul(a ^ (b << 16 | b >>> 16), 0x9E3779B1) ^ Math.imul(b, 0x85EBCA6B);
    return Math.imul(mixed ^ mixed >>> 15, 0xC2B2AE35);
}

export class Coder {
    /** tableBits: how many contexts it keeps apart, the same as the coder that packed. */
    constructor(tableBits) {
        this.shift = 32 - tableBits;
        this.odds = new Float32Array(1 << tableBits).fill(0.5);
        this.times = new Uint8Array(1 << tableBits);
        this.checks = new Uint8Array(1 << tableBits);
        this.sets = new Int32Array(1 << 16);
        this.weights = new Float64Array(1 << 12);
        this.end = 1;
        this.slots = new Int32Array(16);
        this.inputs = new Float64Array(33);
        this.start(null);
    }

    /** Another coder that knows what this one learnt. */
    branch() {
        const other = new Coder(32 - this.shift);
        other.odds = this.odds.slice();
        other.times = this.times.slice();
        other.checks = this.checks.slice();
        other.sets = this.sets.slice();
        other.weights = this.weights.slice();
        other.end = this.end;
        return other;
    }

    /**
     * Goes on with these bytes and keeps what it learnt. Without bytes it is taught: each decision is the one it is
     * given.
     */
    start(bytes) {
        this.bytes = bytes;
        this.at = 0;
        this.low = 0;
        this.high = 0xFFFFFFFF;
        this.value = 0;
        for (let i = 0; i < 4; i++) this.value = (this.value << 8 | (bytes?.[this.at++] ?? 0)) >>> 0;
    }

    /** A decision whose chance of being 1 is given, and teaches nothing. */
    bit(taught, one) {
        if (this.bytes === null) return taught;
        const middle = this.low + Math.floor((this.high - this.low) * one);
        const bit = this.value <= middle ? 1 : 0;
        if (bit) this.high = middle; else this.low = middle + 1;
        while (((this.low ^ this.high) & 0xFF000000) === 0) {
            this.value = (this.value << 8 | (this.bytes[this.at++] ?? 0)) >>> 0;
            this.low = this.low << 8 >>> 0;
            this.high = (this.high << 8 | 255) >>> 0;
        }
        return bit;
    }

    /**
     * One decision: kind (below 8) and node tell which, contexts what may predict it, choice (below 64) picks a set of
     * weights. taught: the decision while the coder is taught.
     */
    decide(kind, node, taught, contexts, choice = 0) {
        const count = contexts.length;
        const used = 2 * count + 1;
        const { slots, inputs, odds, times, checks, shift } = this;
        let known = 0;
        for (let i = 0; i < count; i++) {
            const hashed = hash(contexts[i] + Math.imul(i, 0x1F357BD1) | 0, node << 5 | kind);
            const slot = hashed >>> shift;
            const check = hashed & 255;
            slots[i] = slot;
            if (checks[slot] !== check) {
                checks[slot] = check;
                odds[slot] = 0.5;
                times[slot] = 0;
            }
            const seen = times[slot];
            const one = odds[slot];
            inputs[2 * i] = seen === 0 ? 0 : stretched[one * STEPS | 0];
            inputs[2 * i + 1] = seen === 0 ? 0 : (one * 2 - 1) * sure[seen];
            if (seen > 0) known = i + 1;
        }
        inputs[used - 1] = 0.4;
        const place = kind << 12 | Math.min(node, 63);
        const first = this.set(place | choice << 6, used);
        const second = this.set(1 << 15 | place | known << 6, used);
        let sum = 0;
        for (let i = 0; i < used; i++) sum += (this.weights[first + i] + this.weights[second + i]) * inputs[i];
        const predicted = squash(sum);
        const bit = this.bit(taught, Math.min(Math.max(predicted, 0.0004), 0.9996));
        this.learn(first, used, bit, predicted);
        this.learn(second, used, bit, predicted);
        for (let i = 0; i < count; i++) {
            const slot = slots[i];
            const seen = times[slot];
            odds[slot] = Math.min(Math.max(odds[slot] + (bit - odds[slot]) * rate[seen], 0.0005), 0.9995);
            if (seen < 250) times[slot] = seen + 1;
        }
        return bit;
    }

    learn(set, used, bit, predicted) {
        const { weights, inputs } = this;
        const lessons = weights[set + used];
        const step = (bit - predicted) * (0.002 + 0.02 / (1 + lessons * 0.05));
        if (lessons < 1000) weights[set + used] = lessons + 1;
        for (let i = 0; i < used; i++) weights[set + i] += step * inputs[i];
    }

    /** Where a set's weights begin; the count of its lessons follows them. A set belongs to one count of inputs. */
    set(key, used) {
        let from = this.sets[key];
        if (from === 0) {
            from = this.end;
            if (from + used + 1 > this.weights.length) {
                const larger = new Float64Array(this.weights.length * 2);
                larger.set(this.weights);
                this.weights = larger;
            }
            this.weights.fill(0.6 / (used - 1), from, from + used - 1);
            this.sets[key] = from;
            this.end += used + 1;
        }
        return from;
    }

    /** A number, 0 and up: its count of digits, then those after the first. taught: the number while taught. */
    number(kind, taught, contexts, choice = 0) {
        const value = taught + 1;
        let digits = 1;
        while (this.decide(kind, digits, value >>> digits ? 1 : 0, contexts, choice)) digits++;
        let read = 1;
        for (let digit = digits - 2; digit >= 0; digit--) {
            const bit = value >>> digit & 1;
            read = read * 2 + this.decide(kind, 32 + (digits << 7 | Math.min(read, 63)), bit, contexts, choice);
        }
        return read - 1;
    }

    /** A number below count, each as likely as the others. */
    even(taught, count) {
        let low = 0;
        while (count > 1) {
            const half = Math.floor(count / 2);
            if (this.bit(taught < low + half ? 1 : 0, half / count)) count = half;
            else { low += half; count -= half; }
        }
        return low;
    }
}
