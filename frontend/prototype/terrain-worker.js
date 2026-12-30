// PROTOTYPE: landscape-worker.js without the building. Downloads the finished heights, paints them and serves tiles.
import {
    TILE_SIZE, boundsOf, elevationTile, heightScale, reliefPixels,
} from '../js/landscape-field.js';

const HEIGHT_STEPS = 4095;

let field = null;

self.onmessage = ({ data }) => {
    if (data.colours) load(data.colours).catch(error => self.postMessage({ error: error.message }));
    else sendTile(data);
};

async function load(colours) {
    const [{ grid, stations: rows, stretches: lines }, bytes] = await Promise.all([
        fetch(new URL('./data/landscape.json', import.meta.url)).then(response => response.json()),
        fetch(new URL('./data/heights.gz', import.meta.url)).then(unzipped),
    ]);
    field = { ...grid, heights: heightsOf(bytes, grid.width) };
    const stations = rows.map(([id, name, longitude, latitude, trainsPerDay, aloneKm]) =>
        ({ id, name, longitude, latitude, trainsPerDay, aloneKm }));
    const stretches = lines.map(([trainsPerDay, flat]) => ({ trainsPerDay, points: pairsOf(flat) }));
    const relief = await createImageBitmap(
        new ImageData(reliefPixels(field, colours, heightScale(stations)), field.width, field.height));
    self.postMessage({ stations, stretches, bounds: boundsOf(field), relief }, [relief]);
}

async function unzipped(response) {
    const stream = response.body.pipeThrough(new DecompressionStream('gzip'));
    return new Uint8Array(await new Response(stream).arrayBuffer());
}

/** Undoes build.mjs: differences to the western neighbour, low bytes before high bytes. */
function heightsOf(bytes, width) {
    const cells = bytes.length / 2;
    const heights = new Float32Array(cells);
    for (let i = 0, last = 0; i < cells; i++) {
        if (i % width === 0) last = 0;
        last = (last + bytes[i] + (bytes[cells + i] << 8)) & 0xffff;
        heights[i] = last / HEIGHT_STEPS;
    }
    return heights;
}

function pairsOf(flat) {
    const points = [];
    for (let i = 0; i < flat.length; i += 2) points.push([flat[i], flat[i + 1]]);
    return points;
}

async function sendTile({ tile, z, x, y }) {
    const heights = await createImageBitmap(new ImageData(elevationTile(field, z, x, y), TILE_SIZE, TILE_SIZE));
    self.postMessage({ tile, heights }, [heights]);
}
