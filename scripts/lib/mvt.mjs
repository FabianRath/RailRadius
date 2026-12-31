// Reads Mapbox Vector Tiles (https://github.com/mapbox/vector-tile-spec), already unpacked, without a library.

// Protobuf wire types, and the field numbers and geometry commands of the format
const VARINT = 0;
const FIXED_32 = 5;
const FIXED_64 = 1;
const LENGTH_DELIMITED = 2;
const TILE_LAYER = 3;
const LAYER = { name: 1, feature: 2, key: 3, value: 4, extent: 5 };
const FEATURE = { tags: 2, type: 3, geometry: 4 };
const VALUE = { string: 1, float: 2, double: 3, int: 4, uint: 5, sint: 6, bool: 7 };
const MOVE_TO = 1;
const CLOSE_PATH = 7;
const DEFAULT_EXTENT = 4096;

export const POINT = 1;

/**
 * The features of the tile's layer of this name, in the tile's order, as { type, attributes, parts }: parts are lines,
 * rings (without their closing point) or points, as [across, down] in shares of the tile. Empty without the layer.
 */
export function featuresOf(bytes, layerName) {
    for (const [field, layer] of fieldsOf(bytes)) {
        if (field === TILE_LAYER && textField(layer, LAYER.name) === layerName) return decodeLayer(layer);
    }
    return [];
}

/** The names of the tile's layers. */
export function layerNames(bytes) {
    return [...fieldsOf(bytes)].filter(([field]) => field === TILE_LAYER)
        .map(([, layer]) => textField(layer, LAYER.name));
}

/** The first text the message holds under the field number, as a layer's name; else null. */
function textField(message, number) {
    for (const [field, content] of fieldsOf(message)) if (field === number) return textOf(content);
    return null;
}

function decodeLayer(layer) {
    const keys = [];
    const values = [];
    const features = [];
    let extent = DEFAULT_EXTENT;
    for (const [field, value] of fieldsOf(layer)) {
        if (field === LAYER.key) keys.push(textOf(value));
        else if (field === LAYER.value) values.push(valueOf(value));
        else if (field === LAYER.feature) features.push(Object.fromEntries(fieldsOf(value)));
        else if (field === LAYER.extent) extent = value;
    }
    return features.map(feature => ({
        type: feature[FEATURE.type],
        attributes: attributesOf([...varints(feature[FEATURE.tags])], keys, values),
        parts: partsOf([...varints(feature[FEATURE.geometry])], extent, feature[FEATURE.type]),
    }));
}

/** tags: pairs of a key's and a value's index. */
function attributesOf(tags, keys, values) {
    const attributes = {};
    for (let i = 0; i < tags.length; i += 2) attributes[keys[tags[i]]] = values[tags[i + 1]];
    return attributes;
}

function valueOf(message) {
    for (const [field, value] of fieldsOf(message)) {
        if (field === VALUE.string) return textOf(value);
        if (field === VALUE.float) return dataView(value).getFloat32(0, true);
        if (field === VALUE.double) return dataView(value).getFloat64(0, true);
        if (field === VALUE.int || field === VALUE.uint) return value;
        if (field === VALUE.sint) return zigzag(value);
        if (field === VALUE.bool) return value !== 0;
    }
    return null;
}

const dataView = bytes => new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);

function partsOf(geometry, extent, type) {
    const parts = [];
    let x = 0;
    let y = 0;
    for (let i = 0; i < geometry.length;) {
        const command = geometry[i] & 7;
        const count = geometry[i++] >> 3;
        if (command === CLOSE_PATH) continue;
        for (let point = 0; point < count; point++) {
            x += zigzag(geometry[i++]);
            y += zigzag(geometry[i++]);
            // A MoveTo of several points is that many points, not one part
            if (command === MOVE_TO && (type === POINT || point === 0)) parts.push([]);
            parts.at(-1).push([x / extent, y / extent]);
        }
    }
    return parts;
}

const zigzag = number => (number >>> 1) ^ -(number & 1);

const textOf = bytes => new TextDecoder().decode(bytes);

/** The message's [field number, value]: a number, or the bytes of a text, a list or another message. */
function* fieldsOf(bytes) {
    const position = { at: 0 };
    while (position.at < bytes.length) {
        const tag = varint(bytes, position);
        const wireType = tag & 7;
        if (wireType === VARINT) {
            yield [tag >> 3, varint(bytes, position)];
        } else if (wireType === LENGTH_DELIMITED) {
            const length = varint(bytes, position);
            yield [tag >> 3, bytes.subarray(position.at, position.at += length)];
        } else if (wireType === FIXED_32 || wireType === FIXED_64) {
            yield [tag >> 3, bytes.subarray(position.at, position.at += wireType === FIXED_64 ? 8 : 4)];
        } else {
            throw new Error(`Unknown wire type ${wireType} in a tile`);
        }
    }
}

function* varints(bytes = []) {
    const position = { at: 0 };
    while (position.at < bytes.length) yield varint(bytes, position);
}

/** Multiplies instead of shifting, as a value may be longer than 32 bits. */
function varint(bytes, position) {
    let value = 0;
    let scale = 1;
    let byte;
    do {
        byte = bytes[position.at++];
        value += (byte & 127) * scale;
        scale *= 128;
    } while (byte & 128);
    return value;
}
