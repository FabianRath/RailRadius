// Writes backend/data/graph-layout.tsv.gz, where each station lies in the picture of the whole network (#488), from a
// running server's /api/graph, as laying it out takes too long for the server. A station the file lacks the server
// places beside its neighbours, so the file outlives the weekly data refresh: run this when the picture looks off, or
// after a large change such as a new country, then deploy it with scripts/deploy.sh data.
// Usage: node scripts/graph-layout.mjs [server] [file]   (default http://localhost:8080, on the full data)
import { mkdir, rename, writeFile } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { gzipSync } from 'node:zlib';
import { layOutNetwork } from './lib/network-layout.mjs';

const DEFAULT_SERVER = 'http://localhost:8080';

async function readGraph(server) {
    const url = new URL('/api/graph', server);
    const response = await fetch(url);
    if (!response.ok) throw new Error(`HTTP ${response.status} for ${url}`);
    const graph = await response.json();
    // A server without timetables answers empty lists, which must not replace a good file
    if (graph.stations.length === 0) throw new Error(`${url} has no stations; has the server loaded its data?`);
    return graph;
}

/** The file's text before gzip: a line `station ID, tab, x, tab, y` per station, in whole numbers. */
export function encodeLayout(stations, x, y) {
    return stations.map(([id], index) => `${id}\t${Math.round(x[index])}\t${Math.round(y[index])}\n`).join('');
}

async function writeLayout(file, text) {
    const gzipped = gzipSync(text, { level: 9 });
    await mkdir(dirname(file), { recursive: true });
    await writeFile(`${file}.part`, gzipped);
    await rename(`${file}.part`, file);
    return gzipped.length;
}

async function main(server, file) {
    const { stations, links } = await readGraph(server);
    console.log(`Laying out ${stations.length} stations and ${links.length / 2} links ...`);
    const startMs = Date.now();
    const { x, y } = layOutNetwork(stations.length, Int32Array.from(links));
    const seconds = ((Date.now() - startMs) / 1000).toFixed(1);
    const bytes = await writeLayout(file, encodeLayout(stations, x, y));
    console.log(`${file}: laid out in ${seconds} s, ${(bytes / 1e3).toFixed(0)} KB`);
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
    const root = dirname(dirname(fileURLToPath(import.meta.url)));
    const file = process.argv[3] ?? `${root}/backend/data/graph-layout.tsv.gz`;
    await main(process.argv[2] ?? DEFAULT_SERVER, resolve(file));
}
