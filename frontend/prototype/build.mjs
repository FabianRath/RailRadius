// PROTOTYPE, never merge: builds the finished landscape and graph once, as the server's data build would, so the page
// only has to download them. Needs the backend of the launch entry "prototype-pages".
// Run: node frontend/prototype/build.mjs landscape   and   node frontend/prototype/build.mjs graph
import { writeFile } from 'node:fs/promises';
import { gzipSync } from 'node:zlib';
import { MAP_TILES_URL } from '../js/config.js';
import { flattenWater, heightField, thinned, withAloneKm } from '../js/landscape-field.js';
import { waterMask, waterTilesOver } from '../js/water-tiles.js';
import { createLayout, isSettled, stepLayout } from '../js/network-layout.js';

const API = process.env.PROTOTYPE_API ?? 'http://localhost:8085/api/admin/debug';
const HEIGHT_STEPS = 4095;
const WHOLE_NETWORK_START_ALPHA = 0.05;
const out = name => new URL(`./data/${name}`, import.meta.url);
const started = performance.now();
const log = text => console.log(`${((performance.now() - started) / 1000).toFixed(1)} s  ${text}`);

async function fetchDebug(name) {
    const response = await fetch(`${API}/${name}`, { headers: { 'X-Admin-Token': 'dev' } });
    if (!response.ok) throw new Error(`${name}: HTTP ${response.status}`);
    return response.json();
}

const round = (value, digits) => Number(value.toFixed(digits));

async function buildLandscape() {
    const { stations, stretches } = await fetchDebug('landscape');
    log(`${stations.length} stations, ${stretches.length} stretches`);
    const field = heightField(stations, stretches);
    log(`grid ${field.width} x ${field.height}`);
    const { tiles: [template] } = await (await fetch(MAP_TILES_URL)).json();
    const water = await Promise.all(waterTilesOver(field).map(async ([z, x, y]) => {
        const url = template.replace('{z}', z).replace('{x}', x).replace('{y}', y);
        return { z, x, y, bytes: new Uint8Array(await (await fetch(url)).arrayBuffer()) };
    }));
    flattenWater(field, waterMask(field, water), stations);
    log(`${water.length} water tiles`);
    // 12 bit heights, each as the difference to its western neighbour, low bytes before high bytes: gzip likes both
    const cells = field.heights.length;
    const bytes = new Uint8Array(2 * cells);
    for (let i = 0, last = 0; i < cells; i++) {
        if (i % field.width === 0) last = 0;
        const height = Math.round(field.heights[i] * HEIGHT_STEPS);
        const difference = (height - last) & 0xffff;
        bytes[i] = difference & 0xff;
        bytes[cells + i] = difference >> 8;
        last = height;
    }
    const heights = gzipSync(bytes, { level: 9 });
    await writeFile(out('heights.gz'), heights);
    const { left, top, cell, width, height, cellKm } = field;
    const json = JSON.stringify({
        grid: { left, top, cell, width, height, cellKm },
        stations: withAloneKm(stations).map(station => [station.id, station.name, round(station.longitude, 5),
            round(station.latitude, 5), round(station.trainsPerDay, 1), round(station.aloneKm, 1)]),
        stretches: stretches.map(({ points, trainsPerDay }) => [round(trainsPerDay, 1),
            thinned(points, cellKm).flat().map(degrees => round(degrees, 4))]),
    });
    await writeFile(out('landscape.json'), json);
    log(`heights ${(heights.length / 1e6).toFixed(2)} MB, stations and tracks `
        + `${(gzipSync(json).length / 1e6).toFixed(2)} MB gzipped`);
}

async function buildGraph() {
    const [{ stations, connections }, landscape] = await Promise.all([fetchDebug('network'), fetchDebug('landscape')]);
    const places = new Map(landscape.stations.map(station => [station.id, station]));
    const links = Int32Array.from(connections.flatMap(({ from, to }) => [from, to]));
    const layout = createLayout(stations.length, links, WHOLE_NETWORK_START_ALPHA);
    while (!isSettled(layout)) stepLayout(layout);
    log(`${stations.length} stations laid out`);
    const json = JSON.stringify({
        stations: stations.map(({ id, name, country }, node) => [id, name, country,
            Math.round(layout.x[node]), Math.round(layout.y[node]),
            round(places.get(id)?.longitude ?? 0, 4), round(places.get(id)?.latitude ?? 0, 4)]),
        links: Array.from(links),
    });
    await writeFile(out('graph.json'), json);
    log(`graph ${(gzipSync(json).length / 1e6).toFixed(2)} MB gzipped`);
}

await { landscape: buildLandscape, graph: buildGraph }[process.argv[2]]();
