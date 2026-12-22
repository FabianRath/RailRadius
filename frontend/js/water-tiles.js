// Where the admin landscape's sea and large lakes lie (#371), from the `water` layer of the map's own vector tiles, so
// the flat water ends at the coast the map draws. DOM-free, so the worker and node --test can import it.

// The coarsest tiles that keep København and Helsingborg on land; about 110 of them cover Europe
const WATER_ZOOM = 6;
const WATER_LAYER = 'water';
const SEA = 1;
const LAKE = 2;
// Rivers and ponds follow the terrain, or every city on a river would be cut in two
const FLAT_CLASSES = { ocean: SEA, lake: LAKE };
const MIN_LAKE_KM2 = 50;

// Protobuf wire types, and the field numbers and geometry commands of the Mapbox Vector Tile format
const VARINT = 0;
const FIXED_64 = 1;
const LENGTH_DELIMITED = 2;
const TILE_LAYER = 3;
const LAYER = { name: 1, feature: 2, key: 3, value: 4, extent: 5 };
const FEATURE = { tags: 2, geometry: 4 };
const STRING_VALUE = 1;
const MOVE_TO = 1;
const CLOSE_PATH = 7;
const DEFAULT_EXTENT = 4096;

/** [z, x, y] of the tiles that cover the grid. */
export function waterTilesOver({ left, top, cell, width, height }) {
    const tiles = 2 ** WATER_ZOOM;
    const indexOf = position => Math.max(0, Math.min(tiles - 1, Math.floor(position * tiles)));
    const covering = [];
    for (let x = indexOf(left); x <= indexOf(left + width * cell); x++) {
        for (let y = indexOf(top); y <= indexOf(top + height * cell); y++) covering.push([WATER_ZOOM, x, y]);
    }
    return covering;
}

/** Marks the grid's cells in the sea or a large lake with a number above 0. tiles: { z, x, y, bytes } each. */
export function waterMask(grid, tiles) {
    const mask = new Uint8Array(grid.width * grid.height);
    for (const { z, x, y, bytes } of tiles) {
        const gridAt = (tile, share, start) => ((tile + share) / 2 ** z - start) / grid.cell;
        for (const { kind, rings } of waterAreas(bytes)) {
            fill(grid, mask, kind, rings.map(ring =>
                ring.map(([across, down]) => [gridAt(x, across, grid.left), gridAt(y, down, grid.top)])));
        }
    }
    dropSmallLakes(grid, mask);
    return mask;
}

/** Fills the area between the rings (even-odd, so a ring within another is an island). */
function fill({ width, height }, mask, kind, rings) {
    const crossingsByRow = new Map();
    for (const ring of rings) {
        ring.forEach(([x1, y1], index) => {
            const [x2, y2] = ring[(index + 1) % ring.length];
            const end = Math.min(height, Math.max(y1, y2));
            for (let row = Math.max(0, Math.ceil(Math.min(y1, y2))); row < end; row++) {
                if (!crossingsByRow.has(row)) crossingsByRow.set(row, []);
                crossingsByRow.get(row).push(x1 + (x2 - x1) * (row - y1) / (y2 - y1));
            }
        });
    }
    for (const [row, crossings] of crossingsByRow) {
        crossings.sort((a, b) => a - b);
        for (let i = 0; i + 1 < crossings.length; i += 2) {
            const from = Math.max(0, Math.ceil(crossings[i]));
            const to = Math.min(width, Math.ceil(crossings[i + 1]));
            if (from < to) mask.fill(kind, row * width + from, row * width + to);
        }
    }
}

/** Measured on the grid, as the tiles cut a lake into pieces. */
function dropSmallLakes({ width, cellKm }, mask) {
    const minCells = MIN_LAKE_KM2 / cellKm ** 2;
    const seen = new Uint8Array(mask.length);
    for (let start = 0; start < mask.length; start++) {
        if (mask[start] !== LAKE || seen[start]) continue;
        const lake = [start];
        seen[start] = 1;
        for (let next = 0; next < lake.length; next++) {
            const i = lake[next];
            for (const neighbour of [i - 1, i + 1, i - width, i + width]) {
                if (mask[neighbour] !== LAKE || seen[neighbour]) continue;
                seen[neighbour] = 1;
                lake.push(neighbour);
            }
        }
        if (lake.length < minCells) for (const i of lake) mask[i] = 0;
    }
}

/** The tile's sea and lakes as { kind, rings }, points as [across, down] in shares of the tile. */
function waterAreas(bytes) {
    for (const [field, layer] of fieldsOf(bytes)) {
        if (field === TILE_LAYER && layerName(layer) === WATER_LAYER) return areasOf(layer);
    }
    return [];
}

function layerName(layer) {
    for (const [field, value] of fieldsOf(layer)) if (field === LAYER.name) return textOf(value);
    return null;
}

function areasOf(layer) {
    const keys = [];
    const values = [];
    const features = [];
    let extent = DEFAULT_EXTENT;
    for (const [field, value] of fieldsOf(layer)) {
        if (field === LAYER.key) keys.push(textOf(value));
        else if (field === LAYER.value) values.push(stringValue(value));
        else if (field === LAYER.feature) features.push(Object.fromEntries(fieldsOf(value)));
        else if (field === LAYER.extent) extent = value;
    }
    return features.flatMap(feature => {
        const kind = FLAT_CLASSES[classOf([...varints(feature[FEATURE.tags])], keys, values)];
        return kind ? [{ kind, rings: ringsOf([...varints(feature[FEATURE.geometry])], extent) }] : [];
    });
}

/** tags: pairs of a key's and a value's index. */
function classOf(tags, keys, values) {
    for (let i = 0; i < tags.length; i += 2) if (keys[tags[i]] === 'class') return values[tags[i + 1]];
    return null;
}

/** The value if it is a string, as a water area's class is. */
function stringValue(value) {
    for (const [field, content] of fieldsOf(value)) if (field === STRING_VALUE) return textOf(content);
    return null;
}

function ringsOf(geometry, extent) {
    const rings = [];
    let x = 0;
    let y = 0;
    for (let i = 0; i < geometry.length;) {
        const command = geometry[i] & 7;
        const count = geometry[i++] >> 3;
        if (command === CLOSE_PATH) continue;
        for (let point = 0; point < count; point++) {
            x += zigzag(geometry[i++]);
            y += zigzag(geometry[i++]);
            if (command === MOVE_TO) rings.push([]);
            rings.at(-1).push([x / extent, y / extent]);
        }
    }
    return rings;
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
        } else {
            position.at += wireType === FIXED_64 ? 8 : 4;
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
