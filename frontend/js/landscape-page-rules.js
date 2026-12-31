// The rules of the landscape page (#465): the server's files (data-pipeline.md "The landscape's files"), where the
// painted relief lies and what a station says. DOM-free, for node --test.
import { t } from './i18n.js';

const FORMAT = 1;
const HEADER_BYTES = 56;

// Web Mercator from 0 to 1 over the world, y southwards, back to degrees
const longitudeOf = x => x * 360 - 180;
const latitudeOf = y => Math.atan(Math.sinh(Math.PI * (1 - 2 * y))) * 180 / Math.PI;

/**
 * A heights file as the grid that landscape-field's reliefPixels and elevationTile read. The heights stay as the
 * file's 16-bit steps, which `unit` scales to 0..1: half the memory of floats, which counts for 15 million cells on
 * a phone. `busiest` is the trains a day at height 1.
 */
export function decodeHeights(buffer) {
    const header = new DataView(buffer);
    if (header.getInt32(0, true) !== FORMAT) throw new Error('Unknown format of the landscape heights');
    const width = header.getInt32(4, true);
    const height = header.getInt32(8, true);
    const cells = width * height;
    const low = new Uint8Array(buffer, HEADER_BYTES, cells);
    const high = new Uint8Array(buffer, HEADER_BYTES + cells, cells);
    const heights = new Uint16Array(cells);
    // Each value is the one above it plus the differences of its row so far
    const above = new Uint16Array(width);
    for (let y = 0, i = 0; y < height; y++) {
        for (let x = 0, run = 0; x < width; x++, i++) {
            run = (run + (low[i] | high[i] << 8)) & 0xffff;
            above[x] += run;
            heights[i] = above[x];
        }
    }
    return {
        width, height, heights, unit: 1 / header.getInt32(12, true),
        left: header.getFloat64(16, true), top: header.getFloat64(24, true), cell: header.getFloat64(32, true),
        cellKm: header.getFloat64(40, true), busiest: header.getFloat64(48, true),
    };
}

/**
 * The box of the painted relief as [[west, south], [east, north]]. A sample lies at left + column * cell, but a pixel
 * of the picture covers a whole cell around it, so the box starts half a cell up and left, else the full picture would
 * shift against the coarse one.
 */
export function reliefBounds({ left, top, cell, width, height }) {
    const west = left - cell / 2;
    const north = top - cell / 2;
    return [[longitudeOf(west), latitudeOf(north + height * cell)],
        [longitudeOf(west + width * cell), latitudeOf(north)]];
}

/** The stations file: stations busiest first, and the stretches of track with their points as [lon, lat]. */
export function parseLandscape({ stations, stretches }) {
    return {
        stations: stations.map(([id, name, longitude, latitude, trainsPerDay, aloneKm]) =>
            ({ id, name, longitude, latitude, trainsPerDay, aloneKm })),
        stretches: stretches.map(([trainsPerDay, flat]) => ({
            trainsPerDay,
            points: Array.from({ length: flat.length / 2 }, (_, i) => [flat[2 * i], flat[2 * i + 1]]),
        })),
    };
}

/** What a station's label says: its name and its trains on an average day. */
export function stationLabel({ name, longitude, latitude, trainsPerDay }) {
    return { longitude, latitude, text: `${name}: ${trainsText(trainsPerDay)}` };
}

export function trainsText(trainsPerDay) {
    const count = Math.round(trainsPerDay);
    return count === 0 ? t('landscape.underOneTrain') : t('landscape.trains', { count });
}
