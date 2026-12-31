// Compares a base map file (#479) with tiles of OpenFreeMap that are stored as z/x/y.pbf, feature by feature, for the
// tiles of zoom <from> and deeper that the file holds. Only stored tiles: their terms forbid fetching them by script.
// Lines and areas: how many points of one lie more than 1 CSS px from every line of the other, measured just before the
// next zoom level and only within the tile. Labels: which are missing, extra, moved or in another order.
// Usage: node compare.mjs <base.pmtiles> <folder of z/x/y.pbf> [<from zoom>]
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { featuresOf, POINT } from '../lib/mvt.mjs';
import { Archive, tileId } from './pmtiles.mjs';

// A tile is 512 CSS px wide at its zoom level and twice that just before the next
const PX_PER_TILE = 1024;
const CELL_PX = 16;
const FAR_PX = 256;
const LABEL_LAYERS = ['city', 'city_large', 'country_minor', 'country_major'];
const SOURCE_LAYERS = ['water', 'waterway', 'landcover', 'boundary', 'place'];
const LINE = 2;

/** The layer of BaseMapTiles.java that shows this feature of OpenFreeMap's, or null. */
function layerOf(source, { type, attributes }, zoom) {
    if (source === 'water') {
        if (type === POINT || type === LINE || attributes.brunnel === 'tunnel') return null;
        return attributes.class === 'ocean' || attributes.class === 'lake' ? 'water' : 'river_pond';
    }
    if (source === 'waterway') return type === LINE ? 'waterway' : null;
    if (source === 'landcover') {
        return zoom <= 7 && ['glacier', 'ice_shelf'].includes(attributes.subclass) ? attributes.subclass : null;
    }
    if (source === 'boundary') {
        if (attributes.admin_level === 4) return 'state';
        if (attributes.admin_level !== 2 || zoom < 5 && attributes.claimed_by !== undefined) return null;
        return attributes.maritime === 1 ? 'country_sea' : 'country';
    }
    if (attributes.class === 'city' && zoom <= 13) {
        return attributes.rank > 3 ? 'city' : zoom <= 11 ? 'city_large' : null;
    }
    if (attributes.class === 'country' && zoom <= 7) {
        return attributes.rank > 1 ? 'country_minor' : zoom <= 5 ? 'country_major' : null;
    }
    return null;
}

const insideTile = ([x, y]) => x >= 0 && y >= 0 && x < 1 && y < 1;
const textOf = attributes => (attributes['name:nonlatin'] !== undefined ? attributes['name:latin']
    : attributes.name_en ?? attributes.name);

/** { layer: [{ parts, name }] } of what the page draws of OpenFreeMap's tile. */
function drawnOf(bytes, zoom) {
    const layers = {};
    for (const source of SOURCE_LAYERS) {
        for (const feature of featuresOf(bytes, source)) {
            const layer = layerOf(source, feature, zoom);
            // A label is drawn by the tile its point lies in
            const parts = source === 'place' ? feature.parts.filter(([point]) => insideTile(point)) : feature.parts;
            if (layer && parts.length) (layers[layer] ??= []).push({ parts, name: textOf(feature.attributes) });
        }
    }
    return layers;
}

function ourLayer(bytes, layer) {
    return featuresOf(bytes, layer).map(({ parts, attributes }) => ({ parts, name: attributes.name }));
}

/** The segments of the features' parts, in pixels, found by the cell they cross. */
function segmentsOf(features, closed) {
    const cells = new Map();
    for (const { parts } of features) {
        for (const part of parts) {
            const count = closed ? part.length : part.length - 1;
            for (let i = 0; i < count; i++) {
                const segment = [...part[i], ...part[(i + 1) % part.length]].map(share => share * PX_PER_TILE);
                const [ax, ay, bx, by] = segment.map(px => Math.floor(px / CELL_PX));
                for (let x = Math.min(ax, bx); x <= Math.max(ax, bx); x++) {
                    for (let y = Math.min(ay, by); y <= Math.max(ay, by); y++) {
                        const key = `${x},${y}`;
                        if (!cells.has(key)) cells.set(key, []);
                        cells.get(key).push(segment);
                    }
                }
            }
        }
    }
    return cells;
}

/** How far a point lies from the nearest segment, as far as 1 px matters: FAR_PX when none is near. */
function distanceTo(cells, x, y) {
    let best = FAR_PX;
    const column = Math.floor(x / CELL_PX);
    const row = Math.floor(y / CELL_PX);
    for (let across = column - 1; across <= column + 1; across++) {
        for (let down = row - 1; down <= row + 1; down++) {
            for (const [ax, ay, bx, by] of cells.get(`${across},${down}`) ?? []) {
                const [dx, dy] = [bx - ax, by - ay];
                const length = dx * dx + dy * dy;
                const t = length ? Math.max(0, Math.min(1, ((x - ax) * dx + (y - ay) * dy) / length)) : 0;
                best = Math.min(best, Math.hypot(x - ax - t * dx, y - ay - t * dy));
            }
        }
    }
    return best;
}

/** { points, away } of the points of `from` within the tile: how many lie more than 1 px from `to`. */
function awayFrom(from, to, closed) {
    const cells = segmentsOf(to, closed);
    let points = 0;
    let away = 0;
    for (const { parts } of from) {
        for (const point of parts.flat()) {
            if (!insideTile(point)) continue;
            points++;
            if (distanceTo(cells, point[0] * PX_PER_TILE, point[1] * PX_PER_TILE) > 1) away++;
        }
    }
    return { points, away };
}

function compareLabels(theirs, ours) {
    const names = list => list.map(label => label.name);
    const [a, b] = [names(theirs), names(ours)];
    const at = label => label.parts[0][0].map(share => share * PX_PER_TILE);
    const moved = theirs.filter(label => {
        const same = ours.find(other => other.name === label.name);
        return same && Math.hypot(at(label)[0] - at(same)[0], at(label)[1] - at(same)[1]) > 1;
    });
    const common = a.filter(name => b.includes(name));
    return {
        missing: a.filter(name => !b.includes(name)), extra: b.filter(name => !a.includes(name)),
        moved: names(moved), reordered: common.join('\n') !== b.filter(name => a.includes(name)).join('\n'),
    };
}

/** [z, x, y, file] of the stored tiles from zoom `from` on. */
function storedTiles(folder, from) {
    return fs.readdirSync(folder, { recursive: true }).filter(name => name.endsWith('.pbf')).map(name => {
        const [z, x, y] = name.slice(0, -4).split(path.sep).slice(-3).map(Number);
        return [z, x, y, path.join(folder, name)];
    }).filter(([z]) => z >= from);
}

function compare(file, folder, from) {
    const archive = new Archive(file);
    const totals = {};
    let compared = 0;
    let absent = 0;
    for (const [z, x, y, stored] of storedTiles(folder, from)) {
        const entry = z <= archive.maxZoom && archive.find(tileId(z, x, y));
        if (!entry) {
            absent++;
            continue;
        }
        compared++;
        let bytes = fs.readFileSync(stored);
        if (bytes[0] === 0x1f && bytes[1] === 0x8b) bytes = zlib.gunzipSync(bytes);
        const theirs = drawnOf(bytes, z);
        const ourBytes = zlib.brotliDecompressSync(archive.read(entry));
        for (const layer of ['water', 'river_pond', 'waterway', 'glacier', 'ice_shelf', 'state', 'country',
            'country_sea', ...LABEL_LAYERS]) {
            const [a, b] = [theirs[layer] ?? [], ourLayer(ourBytes, layer)];
            if (!a.length && !b.length) continue;
            const where = `${z}/${x}/${y} ${layer}`;
            const total = totals[`z${z} ${layer}`] ??= { points: 0, lost: 0, added: 0, missing: 0, extra: 0 };
            if (LABEL_LAYERS.includes(layer)) {
                const { missing, extra, moved, reordered } = compareLabels(a, b);
                total.points += a.length;
                total.missing += missing.length;
                total.extra += extra.length;
                if (missing.length || extra.length || moved.length || reordered) {
                    console.log(where, JSON.stringify({ missing, extra, moved, reordered }));
                }
            } else {
                const closed = !['waterway', 'state', 'country', 'country_sea'].includes(layer);
                const lost = awayFrom(a, b, closed);
                const added = awayFrom(b, a, closed);
                total.points += lost.points;
                total.lost += lost.away;
                total.added += added.away;
                if (lost.away || added.away) console.log(where, `lost ${lost.away}/${lost.points}, added ${added.away}`);
            }
        }
    }
    console.table(totals);
    console.log(`Compared ${compared} tiles; ${absent} stored tiles are not in the file`);
}

compare(process.argv[2], process.argv[3], Number(process.argv[4] ?? 0));
