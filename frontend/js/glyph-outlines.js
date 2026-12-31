// The map's label letters, drawn from their outlines, which are a fifth of the pictures the map host sends for them
// (#480). The outlines and the way they are turned into distance fields are those the host's files were made with (Noto
// Sans 1.06, fontnik), so the letters are the same to the pixel. DOM-free, so node --test can import it.

// Space around a letter in its picture, how far outside a letter the picture still tells the distance, and how much
// of its range is for the inside, as fontnik has them
const BORDER_PX = 3;
const RADIUS_PX = 8;
const INSIDE_SHARE = 0.25;
// Farther from a letter its picture is empty
const REACH_PX = RADIUS_PX * (1 - INSIDE_SHARE);
// How far a curve may be from the straight lines drawn for it, squared
const CURVE_TOLERANCE = 0.25;
// From the baseline to the top of a line at 24 px, which a letter's height is counted from
const ASCENDER_PX = 26;
const BLOCKS = ['codes', 'advances', 'glyphs', 'kinds', 'parts', 'places', 'ringLengths', 'onCurve', 'signs', 'highs', 'sizes'];

/**
 * Reads a file of scripts/glyphs/pack.mjs: code point -> { advance, rings }, rings of [x, y, is on the curve] in
 * 1/64 px. Throws for a file that is not as long as it says, as a cut-off one or a proxy's error page is.
 */
export function unpackGlyphs(bytes) {
    const head = reader(bytes);
    const codeCount = head.varint();
    const glyphCount = head.varint();
    const lengths = BLOCKS.map(() => head.varint());
    let at = head.position();
    if (at + lengths.reduce((sum, length) => sum + length, 0) !== bytes.length) throw new Error('Damaged glyph file');
    const blocks = Object.fromEntries(BLOCKS.map((name, i) => [name, reader(bytes.subarray(at, at += lengths[i]))]));

    const codes = [];
    let nextCode = 0;
    let nextGlyph = 0;
    for (let i = 0; i < codeCount; i++) {
        const code = nextCode + blocks.codes.varint();
        const glyph = nextGlyph + blocks.glyphs.signed();
        codes.push({ code, glyph, advance: blocks.advances.byte() });
        nextCode = code + 1;
        nextGlyph = glyph + 1;
    }
    const glyphs = [];
    let point = 0;
    let curveBits = 0;
    for (let i = 0; i < glyphCount; i++) {
        const kind = blocks.kinds.varint();
        const count = kind >> 1;
        const rings = [];
        if (kind & 1) {
            for (let part = 0; part < count; part++) {
                const base = glyphs[blocks.parts.varint()];
                const x = 64 * (blocks.places.byte() << 24 >> 24);
                const y = 64 * (blocks.places.byte() << 24 >> 24);
                for (const ring of base) rings.push(ring.map(([px, py, on]) => [px + x, py + y, on]));
            }
        } else {
            let [x, y] = [0, 0];
            for (let ring = 0; ring < count; ring++) {
                const points = [];
                for (let left = blocks.ringLengths.varint(); left > 0; left--) {
                    if (point % 8 === 0) curveBits = blocks.onCurve.byte();
                    const sign = blocks.signs.byte();
                    const highX = highPart((sign / 9 | 0) % 4, blocks.highs);
                    const highY = highPart(sign / 36 | 0, blocks.highs);
                    x += step(sign % 9 / 3 | 0, highX, blocks.sizes);
                    y += step(sign % 3, highY, blocks.sizes);
                    points.push([x, y, curveBits >> point++ % 8 & 1]);
                }
                rings.push(points);
            }
        }
        glyphs.push(rings);
    }
    return new Map(codes.map(({ code, glyph, advance }) => [code, { advance, rings: glyphs[glyph] }]));
}

function highPart(high, highs) {
    return high === 3 ? highs.byte() : high;
}

function step(direction, high, sizes) {
    if (direction === 0) return 0;
    const size = 256 * high + sizes.byte();
    return direction === 1 ? -size : size;
}

function reader(bytes) {
    let at = 0;
    function varint() {
        let value = 0;
        for (let shift = 0; ; shift += 7) {
            const byte = bytes[at++];
            value |= (byte & 127) << shift;
            // Also ends past the file's end, where there is no byte
            if (!(byte >= 128)) return value;
        }
    }
    return {
        varint,
        byte: () => bytes[at++],
        signed() {
            const value = varint();
            return value & 1 ? -(value + 1) / 2 : value / 2;
        },
        position: () => at
    };
}

/**
 * The letter's picture: one byte per pixel telling the distance to its edge, with the measures MapLibre places it by.
 * An empty one for a space.
 */
export function drawGlyph({ advance, rings }) {
    const lines = rings.map(straighten);
    const xs = lines.flatMap(line => line.map(([x]) => x));
    const ys = lines.flatMap(line => line.map(([, y]) => y));
    const [left, right, bottom, top] = xs.length === 0 ? [0, 0, 0, 0]
        : [Math.min(...xs), Math.max(...xs), Math.min(...ys), Math.max(...ys)].map(roundAway);
    const width = right - left;
    const height = top - bottom;
    if (width === 0 || height === 0) return { width: 0, height: 0, left: 0, top: -ASCENDER_PX, advance, bitmap: new Uint8Array() };
    const segments = new Float64Array(4 * lines.reduce((count, line) => count + line.length - 1, 0));
    let next = 0;
    for (const line of lines) {
        const moved = line.map(([x, y]) => [x - left + BORDER_PX, y - bottom + BORDER_PX]);
        for (let i = 1; i < line.length; i++, next += 4) segments.set([...moved[i - 1], ...moved[i]], next);
    }
    const columns = width + 2 * BORDER_PX;
    const rows = height + 2 * BORDER_PX;
    const bitmap = new Uint8Array(columns * rows);
    for (let row = 0; row < rows; row++) {
        const y = rows - row - 0.5;
        const crossings = crossingsAt(segments, y);
        const near = segmentsNear(segments, y);
        for (let column = 0; column < columns; column++) {
            const x = column + 0.5;
            let inside = false;
            for (const crossing of crossings) if (x < crossing) inside = !inside;
            bitmap[row * columns + column] = shade(distanceTo(near, x, y), inside);
        }
    }
    return { width, height, left, top: top - ASCENDER_PX, advance, bitmap };
}

/** 255 deep inside the letter, 191 at its edge, 0 far outside. */
function shade(distancePx, inside) {
    const distance = distancePx * 256 / RADIUS_PX;
    return 255 - Math.trunc(Math.max(0, Math.min(255, (inside ? -distance : distance) + 256 * INSIDE_SHARE)));
}

/** Where the letter's edges cross the row. segments: ax, ay, bx, by of each. */
function crossingsAt(segments, y) {
    const crossings = [];
    for (let i = 0; i < segments.length; i += 4) {
        const ay = segments[i + 1];
        const by = segments[i + 3];
        if (ay > y !== by > y) crossings.push((segments[i + 2] - segments[i]) * (y - ay) / (by - ay) + segments[i]);
    }
    return crossings;
}

/** The edges a picture's row can be near to. */
function segmentsNear(segments, y) {
    const near = [];
    for (let i = 0; i < segments.length; i += 4) {
        const ay = segments[i + 1];
        const by = segments[i + 3];
        if (Math.min(ay, by) - y < REACH_PX && y - Math.max(ay, by) < REACH_PX) {
            near.push(segments[i], ay, segments[i + 2], by);
        }
    }
    return Float64Array.from(near);
}

/** From the point to the nearest edge, at most REACH_PX. */
function distanceTo(segments, x, y) {
    let nearest = REACH_PX ** 2;
    for (let i = 0; i < segments.length; i += 4) {
        const ax = segments[i];
        const ay = segments[i + 1];
        const bx = segments[i + 2];
        const by = segments[i + 3];
        // Most edges are too far off to be the nearest, which their outer limits show without a division
        const outX = x < ax && x < bx ? (ax < bx ? ax : bx) - x : x > ax && x > bx ? x - (ax > bx ? ax : bx) : 0;
        const outY = y < ay && y < by ? (ay < by ? ay : by) - y : y > ay && y > by ? y - (ay > by ? ay : by) : 0;
        if (outX * outX + outY * outY >= nearest) continue;
        const dx = bx - ax;
        const dy = by - ay;
        const squared = dx * dx + dy * dy;
        const along = squared === 0 ? 0 : ((x - ax) * dx + (y - ay) * dy) / squared;
        const nearX = along <= 0 ? ax : along >= 1 ? bx : ax + along * dx;
        const nearY = along <= 0 ? ay : along >= 1 ? by : ay + along * dy;
        const apart = (x - nearX) * (x - nearX) + (y - nearY) * (y - nearY);
        if (apart < nearest) nearest = apart;
    }
    return Math.sqrt(nearest);
}

/** A ring of a TrueType outline as straight lines, in px: two points off the curve in a row have one on it between them. */
function straighten(ring) {
    const first = ring[0][2] ? ring[0] : ring.at(-1)[2] ? ring.at(-1) : middle(ring[0], ring.at(-1));
    const rest = ring[0][2] ? ring.slice(1) : ring.at(-1)[2] ? ring.slice(0, -1) : ring;
    const line = [[first[0] / 64, first[1] / 64]];
    let control = null;
    for (const point of [...rest, [first[0], first[1], 1]]) {
        if (control !== null) bend(line, control, point[2] ? point : middle(control, point));
        else if (point[2]) line.push([point[0] / 64, point[1] / 64]);
        control = point[2] ? null : point;
    }
    return line;
}

// FreeType halves whole numbers
function middle([ax, ay], [bx, by]) {
    return [Math.trunc((ax + bx) / 2), Math.trunc((ay + by) / 2)];
}

function bend(line, [cx, cy], [ex, ey]) {
    const [sx, sy] = line.at(-1);
    addCurve(line, sx, sy, cx / 64, cy / 64, ex / 64, ey / 64);
    line.push([ex / 64, ey / 64]);
}

/** Halves the curve until each part is flat enough for its middle to stand for it, as the Anti-Grain Geometry library does. */
function addCurve(line, x1, y1, x2, y2, x3, y3) {
    const [x12, y12, x23, y23] = [(x1 + x2) / 2, (y1 + y2) / 2, (x2 + x3) / 2, (y2 + y3) / 2];
    const [x, y] = [(x12 + x23) / 2, (y12 + y23) / 2];
    const [dx, dy] = [x3 - x1, y3 - y1];
    const bulge = Math.abs((x2 - x3) * dy - (y2 - y3) * dx);
    if (bulge * bulge <= CURVE_TOLERANCE * (dx * dx + dy * dy)) {
        if (bulge > 0) line.push([x, y]);
        return;
    }
    addCurve(line, x1, y1, x12, y12, x, y);
    addCurve(line, x, y, x23, y23, x3, y3);
}

function roundAway(value) {
    return Math.sign(value) * Math.round(Math.abs(value));
}

/** The letters ({ code, … of drawGlyph } each) as the file MapLibre reads: a protocol buffer of one font. */
export function glyphFile(letters) {
    const entries = letters.map(({ code, width, height, left, top, advance, bitmap }) => {
        const measures = [...number(1, code), ...number(3, width), ...number(4, height), ...number(5, zigzag(left)),
            ...number(6, zigzag(top)), ...number(7, advance)];
        const picture = bitmap.length > 0 ? lengthOf(2, bitmap.length) : [];
        return [...lengthOf(3, measures.length + picture.length + bitmap.length), ...measures, ...picture, bitmap];
    });
    const font = joined([...lengthOf(1, 0), ...lengthOf(2, 0), ...entries.flat()]);
    return joined([...lengthOf(1, font.length), font]).buffer;
}

/** Single bytes and arrays of bytes, one after another. */
function joined(parts) {
    const bytes = new Uint8Array(parts.reduce((sum, part) => sum + (part.length ?? 1), 0));
    let at = 0;
    for (const part of parts) {
        if (part.length === undefined) bytes[at++] = part;
        else {
            bytes.set(part, at);
            at += part.length;
        }
    }
    return bytes;
}

/** What stands before a field of `length` bytes. */
function lengthOf(field, length) {
    return [field << 3 | 2, ...varintBytes(length)];
}

function number(field, value) {
    return [field << 3, ...varintBytes(value)];
}

function varintBytes(value) {
    const bytes = [];
    for (; value > 127; value >>= 7) bytes.push(value & 127 | 128);
    return [...bytes, value];
}

function zigzag(value) {
    return value < 0 ? -2 * value - 1 : 2 * value;
}
