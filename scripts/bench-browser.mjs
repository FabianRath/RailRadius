// Times the browser engine's search in Node (#33), as `bench.sh times` times the server's: it loads the engine the way
// the browser engine check does (engine/js/check.mjs), then searches from each start at transfers
// 0 to 5 with the API's default wait at changes and no journey limit. A fresh search follows one from another start; a
// raised one follows the same start's search with one transfer fewer, from which the engines of older commits go on
// (#187). Prints one line per search, then p50 and p95 per transfer count of both. Node 22 or later (Wasm GC); no other
// dependency. Run it through `scripts/bench.sh browser`. BENCH_HORIZON (4w or all, #274) picks the horizon; without it
// the engine's default, 4 weeks.
// Usage: node bench-browser.mjs <engine dir> <browser file, gzipped or not> <today yyyy-mm-dd> <start>...
import { existsSync, readFileSync } from "node:fs";
import { join, resolve } from "node:path";
import { performance } from "node:perf_hooks";
import { pathToFileURL } from "node:url";
import { startNodeHelper } from "../engine/js/node-helper.mjs";
import { gunzipSync } from "node:zlib";

const MAX_TRANSFERS = 5;
// The API's defaults for a request without a transfer window, as SearchSnapshot uses
const MIN_WAIT_MINUTES = 0;
const MAX_WAIT_MINUTES = 180;
// The network a request without a mode searches, as js/browser-engine.js sends it (#280)
const LIVE_MODE = "live";
const SEARCH_ARGS_WITHOUT_MODE = 6;
const SEARCH_ARGS_WITHOUT_HORIZON = 7;
const HORIZON = process.env.BENCH_HORIZON ?? "4w";
// No journey limit (the largest int)
const NO_JOURNEY_LIMIT = 2147483647;
const GZIP_MAGIC = [0x1f, 0x8b];
const PERCENTILES = [50, 95];

const [engineDir, file, today, ...starts] = process.argv.slice(2);
if (!engineDir || !file || !today || starts.length === 0) {
  console.error("Usage: node bench-browser.mjs <engine dir> <browser file> <today yyyy-mm-dd> <start>...");
  process.exit(1);
}
const engine = await loadEngine(resolve(engineDir));
// perf-check also measures commits from before the mode (#280) and the horizon (#274), whose engine's search takes
// one or two arguments fewer
const MODE_ARGS = engine.search.length > SEARCH_ARGS_WITHOUT_HORIZON ? [LIVE_MODE, HORIZON]
    : engine.search.length > SEARCH_ARGS_WITHOUT_MODE ? [LIVE_MODE] : [];
if (process.env.BENCH_HORIZON && MODE_ARGS.length < 2) {
  console.error("This engine has no horizon: unset BENCH_HORIZON");
  process.exit(1);
}

const bytes = readFileSync(file);
const gzipped = GZIP_MAGIC.every((byte, i) => bytes[i] === byte);
const loadStartMs = performance.now();
engine.load(new Int8Array(gzipped ? gunzipSync(bytes) : bytes), today);
console.log(`# loaded ${file} for ${today} in ${Math.round(performance.now() - loadStartMs)} ms`);

if (starts.length < 2) {
  console.error("Give at least two starts: a fresh search must follow one from another start");
  process.exit(1);
}
console.log("kind start transfers stations searchMs");
const fresh = Array.from({ length: MAX_TRANSFERS + 1 }, () => []);
const stationsByStart = new Map(starts.map(start => [start, 0]));
for (let transfers = 0; transfers <= MAX_TRANSFERS; transfers++) {
  for (const start of starts) {
    const { stations, searchMs } = timedSearch("fresh", start, transfers);
    fresh[transfers].push(searchMs);
    stationsByStart.set(start, stationsByStart.get(start) + stations);
  }
}
// The engine answers an unknown start with no stations, so a set that doesn't match the file would time nothing
const unknown = starts.find(start => stationsByStart.get(start) === 0);
if (unknown) {
  console.error(`No station reached from ${unknown}: is it in this file? Use the set of its dataset`);
  process.exit(1);
}
const raised = Array.from({ length: MAX_TRANSFERS + 1 }, () => []);
for (const start of starts) {
  for (let transfers = 0; transfers <= MAX_TRANSFERS; transfers++) {
    raised[transfers].push(timedSearch("raised", start, transfers).searchMs);
  }
}

// The fresh columns come first and as before: perf-check.sh reads them
console.log(`transfers ${PERCENTILES.map(p => `p${p}`).join(" ")} ${PERCENTILES.map(p => `raised-p${p}`).join(" ")}`);
for (let transfers = 0; transfers <= MAX_TRANSFERS; transfers++) {
  const columns = [fresh, raised].flatMap(times => PERCENTILES.map(p => percentile(times[transfers], p)));
  console.log(`${transfers} ${columns.join(" ")}`);
}

function timedSearch(kind, start, transfers) {
  const startMs = performance.now();
  // The rounds are handed over as to the page, so that counts, as sending the stream does on the server
  const stations = engine.search(start, transfers, MIN_WAIT_MINUTES, MAX_WAIT_MINUTES, ...MODE_ARGS, NO_JOURNEY_LIMIT,
    () => {});
  const searchMs = Math.round(performance.now() - startMs);
  console.log(`${kind} ${start} ${transfers} ${stations} ${searchMs}`);
  return { stations, searchMs };
}

/** The nearest-rank percentile of the times. */
function percentile(times, p) {
  const sorted = [...times].sort((a, b) => a - b);
  return sorted[Math.max(0, Math.ceil(p / 100 * sorted.length) - 1)];
}

/**
 * The engine in the directory: the Rust one with its loader engine.js (#273), or for perf-check's older commits
 * TeaVM's, whose loader reads the file itself.
 */
async function loadEngine(dir) {
  const wasm = join(dir, "search.wasm");
  if (existsSync(join(dir, "engine.js"))) {
    const { load } = await import(pathToFileURL(join(dir, "engine.js")).href);
    return (await load(readFileSync(wasm), { startHelper: startNodeHelper(dir) })).exports;
  }
  const { load } = await import(pathToFileURL(join(dir, "wasm-gc-module-runtime.js")).href);
  return (await load(wasm)).exports;
}
