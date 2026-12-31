// Packs letters' outlines; frontend/js/glyph-outlines.js reads them. Numbers of one kind stand together, as they
// compress best so: each block's length first, then the blocks.
export function packGlyphs(font, codes) {
    const blocks = { codes: [], advances: [], glyphs: [], kinds: [], parts: [], places: [], ringLengths: [], onCurve: [], signs: [], highs: [], sizes: [] };
    const order = [];
    const indexOf = new Map();
    function use(id) {
        if (indexOf.has(id)) return;
        font.glyph(id).parts?.forEach(part => use(part.glyph));
        indexOf.set(id, order.length);
        order.push(id);
    }
    codes.forEach(code => use(font.characters.get(code)));
    let nextCode = 0;
    let nextGlyph = 0;
    for (const code of codes) {
        const id = font.characters.get(code);
        varint(blocks.codes, code - nextCode);
        blocks.advances.push(font.advanceOf(id));
        signed(blocks.glyphs, indexOf.get(id) - nextGlyph);
        nextCode = code + 1;
        nextGlyph = indexOf.get(id) + 1;
    }
    const onCurve = [];
    for (const id of order) {
        const { rings, parts } = font.glyph(id);
        blocks.kinds.push(rings ? 2 * rings.length : 2 * parts.length + 1);
        for (const { glyph, x, y } of parts ?? []) {
            varint(blocks.parts, indexOf.get(glyph));
            blocks.places.push((x / 64) & 255, (y / 64) & 255);
        }
        let [lastX, lastY] = [0, 0];
        for (const ring of rings ?? []) {
            varint(blocks.ringLengths, ring.length);
            for (const [x, y, on] of ring) {
                onCurve.push(on);
                step(blocks, x - lastX, y - lastY);
                [lastX, lastY] = [x, y];
            }
        }
    }
    for (let i = 0; i < onCurve.length; i += 8) {
        blocks.onCurve.push(onCurve.slice(i, i + 8).reduce((byte, bit, position) => byte | bit << position, 0));
    }
    const lengths = [];
    varint(lengths, codes.length);
    varint(lengths, order.length);
    for (const block of Object.values(blocks)) varint(lengths, block.length);
    return Buffer.from([...lengths, ...Object.values(blocks).flat()]);
}

/** One byte for both directions and the steps' high parts (up to 2: 3 stands for a byte in `highs`), then the low parts. */
function step({ signs, highs, sizes }, x, y) {
    const direction = value => value < 0 ? 1 : value > 0 ? 2 : 0;
    const [highX, highY] = [Math.abs(x) >> 8, Math.abs(y) >> 8];
    signs.push(direction(x) * 3 + direction(y) + Math.min(highX, 3) * 9 + Math.min(highY, 3) * 36);
    for (const high of [highX, highY]) if (high > 2) highs.push(high);
    if (x) sizes.push(Math.abs(x) & 255);
    if (y) sizes.push(Math.abs(y) & 255);
}

function varint(bytes, value) {
    for (; value > 127; value >>= 7) bytes.push(value & 127 | 128);
    bytes.push(value);
}

function signed(bytes, value) {
    varint(bytes, value < 0 ? -2 * value - 1 : 2 * value);
}
