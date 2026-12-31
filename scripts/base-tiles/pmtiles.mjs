// PMTiles v3 (https://github.com/protomaps/PMTiles/blob/main/spec/v3/spec.md) as far as the base map's build needs it
// (#479): tile IDs, directories, a reader that holds one leaf directory and a few blocks of a file in memory, and a
// writer whose memory does not grow with the number of tiles.
import fs from 'node:fs';
import zlib from 'node:zlib';

export const HEADER_BYTES = 127;
// Where the first tile lies: header and root directory must fit before it
const FIRST_TILE_OFFSET = 16_384;
export const GZIP = 2;
export const BROTLI = 3;
const TILE_TYPE_VECTOR = 1;
const ENTRIES_PER_LEAF = 4096;
// id and run as 4 bytes each, offset as 8, length as 4
const RECORD_BYTES = 20;
const BLOCK_BYTES = 1 << 20;
const CACHED_BLOCKS = 16;
const CACHED_LEAVES = 64;

/** The number of tiles below this zoom level: the ID of its first tile. */
export const zoomStart = zoom => (4 ** zoom - 1) / 3;

/** The tile's position on the Hilbert curve of its zoom, after all tiles of the lower zooms (spec, "Tile IDs"). */
export function tileId(z, x, y) {
    let id = zoomStart(z);
    for (let s = 2 ** (z - 1); s >= 1; s /= 2) {
        const rx = x & s ? 1 : 0;
        const ry = y & s ? 1 : 0;
        id += s * s * (3 * rx ^ ry);
        x &= s - 1;
        y &= s - 1;
        if (ry === 0) {
            if (rx === 1) [x, y] = [s - 1 - x, s - 1 - y];
            [x, y] = [y, x];
        }
    }
    return id;
}

/** [z, x, y] of a tile ID. */
export function tileOf(id) {
    let z = 0;
    while (id >= zoomStart(z + 1)) z++;
    let rest = id - zoomStart(z);
    let x = 0;
    let y = 0;
    for (let s = 1; s < 2 ** z; s *= 2) {
        const rx = Math.floor(rest / 2) % 2;
        const ry = (rest % 2) ^ rx;
        if (ry === 0) {
            if (rx === 1) [x, y] = [s - 1 - x, s - 1 - y];
            [x, y] = [y, x];
        }
        x += s * rx;
        y += s * ry;
        rest = Math.floor(rest / 4);
    }
    return [z, x, y];
}

function varintsInto(out, value) {
    for (; value > 127; value = Math.floor(value / 128)) out.push(value % 128 | 128);
    out.push(value);
}

/** The entries { id, run, length, offset } as a gzipped directory. */
function directoryOf(entries) {
    const out = [];
    varintsInto(out, entries.length);
    entries.forEach((e, k) => varintsInto(out, e.id - (k ? entries[k - 1].id : 0)));
    for (const e of entries) varintsInto(out, e.run);
    for (const e of entries) varintsInto(out, e.length);
    entries.forEach((e, k) => {
        // 0 means right after the previous entry
        const follows = k > 0 && e.offset === entries[k - 1].offset + entries[k - 1].length;
        varintsInto(out, follows ? 0 : e.offset + 1);
    });
    return zlib.gzipSync(Buffer.from(out), { level: 9 });
}

function entriesOf(directory) {
    let at = 0;
    const next = () => {
        let value = 0;
        let scale = 1;
        let byte;
        do {
            byte = directory[at++];
            value += (byte & 127) * scale;
            scale *= 128;
        } while (byte > 127);
        return value;
    };
    const entries = Array.from({ length: next() }, () => ({ id: 0, run: 0, length: 0, offset: 0 }));
    let id = 0;
    for (const e of entries) e.id = id += next();
    for (const e of entries) e.run = next();
    for (const e of entries) e.length = next();
    entries.forEach((e, k) => {
        const value = next();
        e.offset = value === 0 ? entries[k - 1].offset + entries[k - 1].length : value - 1;
    });
    return entries;
}

/** The last index whose entry starts at or before the ID, -1 when the first starts after it. */
function lastUpTo(entries, id) {
    let low = 0;
    let high = entries.length - 1;
    while (low <= high) {
        const middle = low + high >>> 1;
        if (entries[middle].id <= id) low = middle + 1;
        else high = middle - 1;
    }
    return high;
}

function readFully(file, buffer, position) {
    for (let done = 0; done < buffer.length;) {
        const read = fs.readSync(file, buffer, done, buffer.length - done, position + done);
        if (read === 0) throw new Error(`The file ends before byte ${position + buffer.length}`);
        done += read;
    }
    return buffer;
}

/** A PMTiles file opened for reading, with a root and one level of leaf directories at most. */
export class Archive {
    constructor(path) {
        this.path = path;
        this.file = fs.openSync(path, 'r');
        this.size = fs.fstatSync(this.file).size;
        const header = this.#readAt(0, HEADER_BYTES);
        if (header.toString('latin1', 0, 7) !== 'PMTiles' || header[7] !== 3) throw new Error(`Not a tile file: ${path}`);
        const number = k => Number(header.readBigUInt64LE(8 + 8 * k));
        [this.rootAt, this.rootBytes, this.metaAt, this.metaBytes, this.leavesAt, this.leavesBytes, this.dataAt,
            this.dataBytes, this.tiles, this.entryCount, this.contents] = Array.from({ length: 11 }, (_, k) => number(k));
        this.compression = header[98];
        this.minZoom = header[100];
        this.maxZoom = header[101];
        const bound = k => header.readInt32LE(102 + 4 * k) / 1e7;
        this.bounds = [bound(0), bound(1), bound(2), bound(3)];
        this.root = entriesOf(zlib.gunzipSync(this.#readAt(this.rootAt, this.rootBytes)));
        this.leaves = new Map();
        this.blocks = new Map();
    }

    #readAt(position, length) {
        return readFully(this.file, Buffer.alloc(length), position);
    }

    #leaf(entry) {
        let leaf = this.leaves.get(entry.offset);
        if (!leaf) {
            leaf = entriesOf(zlib.gunzipSync(this.#readAt(this.leavesAt + entry.offset, entry.length)));
            if (this.leaves.size >= CACHED_LEAVES) this.leaves.delete(this.leaves.keys().next().value);
            this.leaves.set(entry.offset, leaf);
        }
        return leaf;
    }

    /** The entry that holds the tile, or null. */
    find(id) {
        let entries = this.root;
        for (;;) {
            const entry = entries[lastUpTo(entries, id)];
            if (!entry) return null;
            if (entry.run === 0) entries = this.#leaf(entry);
            else return id < entry.id + entry.run ? entry : null;
        }
    }

    /** The tile of a file of brotli tiles, unpacked, or null where the file has none. */
    tile(z, x, y) {
        const entry = z <= this.maxZoom && this.find(tileId(z, x, y));
        return entry ? zlib.brotliDecompressSync(this.read(entry)) : null;
    }

    /** The entries with tiles from `from` to before `to`, by rising ID, their runs cut to that range. */
    *entries(from = 0, to = Infinity) {
        for (let r = Math.max(0, lastUpTo(this.root, from)); r < this.root.length && this.root[r].id < to; r++) {
            const top = this.root[r];
            const list = top.run === 0 ? this.#leaf(top) : [top];
            for (let i = Math.max(0, lastUpTo(list, from)); i < list.length && list[i].id < to; i++) {
                const { id, run, offset, length } = list[i];
                const first = Math.max(id, from);
                const end = Math.min(id + run, to);
                if (end > first) yield { id: first, run: end - first, offset, length };
            }
        }
    }

    /** The entry's bytes as stored. Neighbouring tiles come from one read of the disk. */
    read({ offset, length }) {
        const start = this.dataAt + offset;
        const block = Math.floor(start / BLOCK_BYTES);
        if (Math.floor((start + length - 1) / BLOCK_BYTES) !== block) return this.#readAt(start, length);
        let bytes = this.blocks.get(block);
        if (!bytes) {
            const at = block * BLOCK_BYTES;
            bytes = this.#readAt(at, Math.min(BLOCK_BYTES, this.size - at));
            if (this.blocks.size >= CACHED_BLOCKS) this.blocks.delete(this.blocks.keys().next().value);
            this.blocks.set(block, bytes);
        }
        const from = start - block * BLOCK_BYTES;
        return bytes.subarray(from, from + length);
    }

    close() {
        fs.closeSync(this.file);
    }
}

/**
 * Writes a PMTiles file: the tiles' bytes as they come, the index to a file beside it, which finish() turns into
 * directories. Tiles must come by rising ID.
 */
export class Writer {
    constructor(path) {
        this.path = path;
        this.file = fs.openSync(path, 'w');
        this.indexPath = `${path}.index`;
        this.index = fs.openSync(this.indexPath, 'w');
        this.dataBytes = 0;
        this.pending = [];
        this.pendingBytes = 0;
        this.records = Buffer.alloc(RECORD_BYTES * 8192);
        this.recordCount = 0;
        this.entryCount = 0;
        this.tiles = 0;
        this.contents = 0;
        this.last = null;
    }

    /** Stores a tile's bytes and returns where, for add(). */
    store(bytes) {
        const place = { offset: this.dataBytes, length: bytes.length };
        this.pending.push(bytes);
        this.pendingBytes += bytes.length;
        this.dataBytes += bytes.length;
        this.contents++;
        if (this.pendingBytes > BLOCK_BYTES) this.#flushData();
        return place;
    }

    /** Points `run` tiles from `id` on at stored bytes. */
    add(id, run, { offset, length }) {
        const last = this.last;
        if (last && id < last.id + last.run) throw new Error(`Tile ${id} comes after tile ${last.id + last.run - 1}`);
        this.tiles += run;
        if (last && last.offset === offset && last.id + last.run === id) {
            last.run += run;
            return;
        }
        this.#record();
        this.last = { id, run, offset, length };
    }

    #flushData() {
        fs.writeSync(this.file, Buffer.concat(this.pending), 0, this.pendingBytes,
            FIRST_TILE_OFFSET + this.dataBytes - this.pendingBytes);
        this.pending = [];
        this.pendingBytes = 0;
    }

    #record() {
        if (!this.last) return;
        const at = this.recordCount * RECORD_BYTES;
        this.records.writeUInt32LE(this.last.id, at);
        this.records.writeUInt32LE(this.last.run, at + 4);
        this.records.writeDoubleLE(this.last.offset, at + 8);
        this.records.writeUInt32LE(this.last.length, at + 16);
        this.entryCount++;
        if (++this.recordCount * RECORD_BYTES === this.records.length) this.#flushRecords();
    }

    #flushRecords() {
        fs.writeSync(this.index, this.records, 0, this.recordCount * RECORD_BYTES);
        this.recordCount = 0;
    }

    /** bounds: west, south, east, north. */
    finish({ minZoom, maxZoom, bounds, metadata }) {
        this.#record();
        this.#flushRecords();
        this.#flushData();
        fs.closeSync(this.index);
        const { root, leaves } = this.#directories();
        const meta = zlib.gzipSync(JSON.stringify(metadata));
        const metaAt = FIRST_TILE_OFFSET + this.dataBytes;
        fs.writeSync(this.file, meta, 0, meta.length, metaAt);
        let leavesBytes = 0;
        for (const leaf of leaves) {
            fs.writeSync(this.file, leaf, 0, leaf.length, metaAt + meta.length + leavesBytes);
            leavesBytes += leaf.length;
        }
        const header = Buffer.alloc(HEADER_BYTES);
        header.write('PMTiles');
        header[7] = 3;
        [HEADER_BYTES, root.length, metaAt, meta.length, metaAt + meta.length, leavesBytes, FIRST_TILE_OFFSET,
            this.dataBytes, this.tiles, this.entryCount, this.contents]
            .forEach((value, k) => header.writeBigUInt64LE(BigInt(value), 8 + 8 * k));
        // Clustered: tiles lie in the order of their IDs, but for repeats, which point back
        header.set([1, GZIP, BROTLI, TILE_TYPE_VECTOR, minZoom, maxZoom], 96);
        bounds.forEach((degrees, k) => header.writeInt32LE(Math.round(degrees * 1e7), 102 + 4 * k));
        header[118] = minZoom;
        fs.writeSync(this.file, Buffer.concat([header, root]), 0, HEADER_BYTES + root.length, 0);
        fs.closeSync(this.file);
        fs.unlinkSync(this.indexPath);
    }

    /** The root directory, and leaf directories when the entries do not fit into it. */
    #directories() {
        const limit = FIRST_TILE_OFFSET - HEADER_BYTES;
        const index = fs.openSync(this.indexPath, 'r');
        const entries = (from, count) => {
            const bytes = readFully(index, Buffer.alloc(count * RECORD_BYTES), from * RECORD_BYTES);
            return Array.from({ length: count }, (_, i) => ({
                id: bytes.readUInt32LE(i * RECORD_BYTES), run: bytes.readUInt32LE(i * RECORD_BYTES + 4),
                offset: bytes.readDoubleLE(i * RECORD_BYTES + 8), length: bytes.readUInt32LE(i * RECORD_BYTES + 16),
            }));
        };
        try {
            if (this.entryCount <= ENTRIES_PER_LEAF) {
                const root = directoryOf(entries(0, this.entryCount));
                if (root.length <= limit) return { root, leaves: [] };
            }
            for (let perLeaf = ENTRIES_PER_LEAF; ;) {
                const leaves = [];
                const top = [];
                let offset = 0;
                for (let from = 0; from < this.entryCount; from += perLeaf) {
                    const list = entries(from, Math.min(perLeaf, this.entryCount - from));
                    const leaf = directoryOf(list);
                    // A run of 0 tells a leaf directory from a tile
                    top.push({ id: list[0].id, run: 0, length: leaf.length, offset });
                    leaves.push(leaf);
                    offset += leaf.length;
                }
                const root = directoryOf(top);
                if (root.length <= limit) return { root, leaves };
                perLeaf = Math.ceil(perLeaf * Math.max(1.2, root.length / limit * 1.05));
            }
        } finally {
            fs.closeSync(index);
        }
    }
}
