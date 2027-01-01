// Reads the outlines of a TrueType font as FreeType gives them to fontnik, the tool that makes MapLibre's usual glyph
// files: at 24 px, in 1/64 px, whole numbers.
const PIXELS = 24;
const ON_CURVE = 1;

export function readFont(file) {
    const data = new DataView(file.buffer, file.byteOffset, file.byteLength);
    const tables = {};
    for (let i = 0; i < data.getUint16(4); i++) {
        const at = 12 + 16 * i;
        tables[file.toString('latin1', at, at + 4)] = data.getUint32(at + 8);
    }
    const unitsPerEm = data.getUint16(tables.head + 18);
    const longOffsets = data.getInt16(tables.head + 50) === 1;
    const metricCount = data.getUint16(tables.hhea + 34);
    const scale = Math.floor((PIXELS * 64 * 65536 + unitsPerEm / 2) / unitsPerEm);
    // FT_MulFix: rounds halves away from zero
    const scaled = value => Math.sign(value) * Math.floor((Math.abs(value) * scale + 0x8000) / 65536);

    const glyphs = new Map();
    function glyph(id) {
        if (!glyphs.has(id)) glyphs.set(id, readGlyph(id));
        return glyphs.get(id);
    }

    function readGlyph(id) {
        const offset = n => longOffsets ? data.getUint32(tables.loca + 4 * n) : 2 * data.getUint16(tables.loca + 2 * n);
        if (offset(id) === offset(id + 1)) return { rings: [] };
        const at = tables.glyf + offset(id);
        const rings = data.getInt16(at);
        return rings < 0 ? readParts(at + 10) : { rings: readRings(at + 10, rings) };
    }

    function readRings(at, count) {
        const ends = Array.from({ length: count }, (_, i) => data.getUint16(at + 2 * i));
        at += 2 * count;
        at += 2 + data.getUint16(at);
        const points = (ends.at(-1) ?? -1) + 1;
        const flags = [];
        while (flags.length < points) {
            const flag = data.getUint8(at++);
            flags.push(flag);
            if (flag & 8) for (let repeat = data.getUint8(at++); repeat > 0; repeat--) flags.push(flag);
        }
        const axis = (short, same) => {
            let value = 0;
            return flags.map(flag => {
                if (flag & short) value += flag & same ? data.getUint8(at++) : -data.getUint8(at++);
                else if (!(flag & same)) value += data.getInt16((at += 2) - 2);
                return scaled(value);
            });
        };
        const xs = axis(2, 16);
        const ys = axis(4, 32);
        return ends.map((end, i) => Array.from({ length: end - (ends[i - 1] ?? -1) }, (_, k) => {
            const point = (ends[i - 1] ?? -1) + 1 + k;
            return [xs[point], ys[point], flags[point] & ON_CURVE];
        }));
    }

    /** A letter made of others, as Ä of A and the dots: { parts: [{ glyph, x, y }] }; rings if a part is turned or scaled. */
    function readParts(at) {
        const parts = [];
        let turned = false;
        for (let flags = 32; flags & 32;) {
            flags = data.getUint16(at);
            const id = data.getUint16(at + 2);
            at += 4;
            const wide = flags & 1;
            let [x, y] = wide ? [data.getInt16(at), data.getInt16(at + 2)] : [data.getInt8(at), data.getInt8(at + 1)];
            at += wide ? 4 : 2;
            const fraction = () => data.getInt16((at += 2) - 2) / 16384;
            let matrix = [1, 0, 0, 1];
            if (flags & 8) {
                const both = fraction();
                matrix = [both, 0, 0, both];
            } else if (flags & 64) matrix = [fraction(), 0, 0, fraction()];
            else if (flags & 128) matrix = [fraction(), fraction(), fraction(), fraction()];
            turned ||= matrix.join() !== '1,0,0,1';
            // ROUND_XY_TO_GRID, which the FreeType of that time obeyed without hinting too
            const place = flags & 4 ? value => Math.floor((scaled(value) + 32) / 64) * 64 : scaled;
            [x, y] = [place(x), place(y)];
            parts.push({ glyph: id, x, y, matrix });
        }
        if (!turned) return { parts };
        return { rings: parts.flatMap(({ glyph: id, x, y, matrix: [a, b, c, d] }) => ringsOf(id).map(ring =>
            ring.map(([px, py, on]) => [Math.round(px * a + py * c) + x, Math.round(px * b + py * d) + y, on]))) };
    }

    function ringsOf(id) {
        const { rings, parts } = glyph(id);
        return rings ?? parts.flatMap(part => ringsOf(part.glyph).map(ring =>
            ring.map(([x, y, on]) => [x + part.x, y + part.y, on])));
    }

    function advanceOf(id) {
        return Math.trunc(scaled(data.getUint16(tables.hmtx + 4 * Math.min(id, metricCount - 1))) / 64);
    }

    return { glyph, ringsOf, advanceOf, characters: readCharacters(data, tables.cmap) };
}

/** Code point -> glyph number, from the font's table for Unicode's first 65,536 characters. */
function readCharacters(data, cmap) {
    const characters = new Map();
    for (let i = 0; i < data.getUint16(cmap + 2); i++) {
        const at = cmap + data.getUint32(cmap + 8 + 8 * i);
        if (data.getUint16(at) !== 4) continue;
        const segments = data.getUint16(at + 6) / 2;
        for (let s = 0; s < segments; s++) {
            const end = data.getUint16(at + 14 + 2 * s);
            const start = data.getUint16(at + 16 + 2 * (segments + s));
            const delta = data.getInt16(at + 16 + 2 * (2 * segments + s));
            const offsetAt = at + 16 + 2 * (3 * segments + s);
            const offset = data.getUint16(offsetAt);
            for (let code = start; code <= end && code !== 0xffff; code++) {
                const id = offset === 0 ? (code + delta) & 0xffff : data.getUint16(offsetAt + offset + 2 * (code - start));
                if (id !== 0) characters.set(code, id);
            }
        }
        break;
    }
    return characters;
}
