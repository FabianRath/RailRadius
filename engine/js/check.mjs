// The build check (#10): the browser engine must show exactly what the server shows. For every gtfs-mini feed
// combination and each of its regions (#258), the backend's BrowserDataFileTest leaves the region's browser file
// (<combination>.<region>.bin) and the server's search snapshot from the region's stations (<combination>.<region>.txt,
// rides as store positions within the region) in one directory, and the snapshot again for the theoretical network
// (<combination>.<region>.theoretical.txt, #280) and for the live one over the whole timetable (.all, #274). This runs
// each snapshot's searches in the compiled engine as the page does (search, rides, #12), in each network mode and
// horizon, and checks they show each station once, with the rides of its first path within the max journey time.
// It does so twice: on several threads, and as in a browser that refuses the memory these take ahead, where the engine
// must go on without helpers. On several threads the memory must not be able to grow once the helpers are there (#473):
// gtfs-mini is too small to give them work, so that it did not grow in these searches would prove nothing.
// What the engine gives back of a loaded quick file must be that unpacked file too, which the page keeps (#486).
// The unpacker's module (#486) must make of each region's packed file (.pack) what the native library made (.unpacked),
// and of the older file and the update (update.older, update.changes) the newer one (update.newer).
// Usage: node check.mjs <engine dir> <check dir>
import { readFileSync, readdirSync } from "node:fs";
import { join, resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { NO_JOURNEY_LIMIT_MINUTES, stationsOfRows } from "../../frontend/js/engine-rules.js";
import { startNodeHelper } from "./node-helper.mjs";

const TODAY_PREFIX = "# today ";
// The network modes and horizons as requests name them, and the infix of each one's files
const NETWORK_MODES = [
  { mode: "live", horizon: "4w", infix: "" },
  { mode: "theoretical", horizon: "4w", infix: ".theoretical" },
  { mode: "live", horizon: "all", infix: ".all" }
];
const SECTION = /^## (\S+) maxTransfers (\d+)$/;
// The snapshot's wait at changes
const MIN_WAIT_MINUTES = 0;
const MAX_WAIT_MINUTES = 180;
// No limit, and one that leaves out some paths
const MAX_JOURNEY_MINUTES = [NO_JOURNEY_LIMIT_MINUTES, 60];

// So that the engine wants helpers on any machine
const PROCESSORS = 8;
// 128 MiB: enough for gtfs-mini, less than the engine takes before it starts a helper
const REFUSING_BROWSER_PAGES = 2_048;

const [engineDir, checkDir] = process.argv.slice(2).map(dir => resolve(dir));
const { load, unpack, update } = await import(pathToFileURL(join(engineDir, "engine.js")).href);

const combinations = readdirSync(checkDir).filter(name => name.endsWith(".bin"))
    .map(name => name.slice(0, -".bin".length)).sort();
if (combinations.length === 0) {
  console.error(`Nothing to check in ${checkDir}: run the backend tests first`);
  process.exit(1);
}
Object.defineProperty(navigator, "hardwareConcurrency", { value: PROCESSORS });
let engine;
let failures = 0;
const several = await startEngine();
if (several.threads === 1 || canGrow(several.memory)) {
  failures++;
  console.log(`DIFF the memory can grow while helpers run, or none runs: ${several.threads} threads`);
}
checkCombinations("");
const refused = await startEngine({ maximum: REFUSING_BROWSER_PAGES });
if (refused.threads !== 1) {
  failures++;
  console.log(`DIFF ${refused.threads} threads in a browser that refuses the memory`);
}
checkCombinations(" without helpers");
for (const combination of combinations) await checkPacked(combination);
await checkUpdate();
console.log(failures === 0 ? "The browser engine shows what the server shows" : `${failures} checks failed`);
process.exit(failures === 0 ? 0 : 1);

/** Loads the engine; answers its threads and its memory, which is made with these limits in place of its own. */
async function startEngine(limits) {
  const { Memory } = WebAssembly;
  let memory;
  WebAssembly.Memory = function (descriptor) {
    memory = new Memory({ ...descriptor, ...limits });
    return memory;
  };
  const { exports, threads } = await load(readFileSync(join(engineDir, "search.wasm")),
      { startHelper: startNodeHelper(engineDir) });
  WebAssembly.Memory = Memory;
  engine = exports;
  return { threads, memory };
}

async function checkPacked(combination) {
  const file = suffix => readFileSync(join(checkDir, `${combination}${suffix}`));
  const unpacked = await unpack(readFileSync(join(engineDir, "unpack.wasm")), new Uint8Array(file(".pack")),
      { startHelper: startNodeHelper(engineDir) });
  if (Buffer.compare(unpacked, file(".unpacked")) === 0) return;
  failures++;
  console.log(`DIFF ${combination}: unpack.wasm unpacks the packed file to other bytes than the native library`);
}

async function checkUpdate() {
  const file = name => new Uint8Array(readFileSync(join(checkDir, name)));
  const newer = await update(readFileSync(join(engineDir, "unpack.wasm")), file("update.older"), file("update.changes"));
  if (Buffer.compare(newer, file("update.newer")) === 0) return;
  failures++;
  console.log("DIFF unpack.wasm applies the update to other bytes than the file it was made to");
}

function canGrow(memory) {
  try {
    memory.grow(1);
    return true;
  } catch {
    return false;
  }
}

function checkCombinations(how) {
  for (const combination of combinations) {
    for (const networkMode of NETWORK_MODES) checkCombination(combination, networkMode, how);
  }
}

function checkCombination(combination, { mode, horizon, infix }, how) {
  const want = readFileSync(join(checkDir, `${combination}${infix}.txt`), "utf8").split("\n");
  // The snapshot pins today, which decides the running days
  engine.load(new Int8Array(readFileSync(join(checkDir, `${combination}.bin`))),
      want[0].slice(TODAY_PREFIX.length));
  if (Buffer.compare(engine.file(), readFileSync(join(checkDir, `${combination}.unpacked`))) !== 0) {
    failures++;
    console.log(`DIFF ${combination}${how}: the engine gives another file back than the native library unpacks to`);
  }
  const stations = JSON.parse(engine.stations());
  const searches = sections(want);
  const unknown = unknownStationDiff(searches[0].start, mode, horizon);
  const upwards = searches.flatMap(section => MAX_JOURNEY_MINUTES.map(limit => ({ section, limit })));
  // Downwards with one limit at a time, the engine answers from its last search
  const downwards = MAX_JOURNEY_MINUTES.flatMap(limit => searches.toReversed().map(section => ({ section, limit })));
  const diff = unknown ?? [...upwards, ...downwards]
      .map(({ section, limit }) => searchDiff(section, limit, mode, horizon, stations)).find(found => found);
  if (diff) {
    failures++;
    console.log(`DIFF ${combination} ${mode} ${horizon}${how}: ${diff}`);
  } else {
    console.log(`OK   ${combination} ${mode} ${horizon}${how}: ${want.length} lines`);
  }
}

/** A station the file lacks, as the page's labels may name one: a search from it finds nothing, it has no rides. */
function unknownStationDiff(knownStart, networkMode, horizon) {
  let rows = 0;
  const total = engine.search("no:such", 1, MIN_WAIT_MINUTES, MAX_WAIT_MINUTES, networkMode, horizon,
      NO_JOURNEY_LIMIT_MINUTES, found => rows += found.length);
  if (total !== 0 || rows !== 0) return `search from an unknown station: ${total} counted, ${rows} values shown`;
  // Only after a search that ran does rides look the station up
  engine.search(knownStart, 1, MIN_WAIT_MINUTES, MAX_WAIT_MINUTES, networkMode, horizon, NO_JOURNEY_LIMIT_MINUTES,
      () => {});
  try {
    engine.rides("no:such");
  } catch {
    return undefined;
  }
  return "rides of an unknown station";
}

/** Each search of a snapshot: start, max transfers and per station its paths, fewest transfers first. */
function sections(lines) {
  const found = [];
  for (const line of lines) {
    const header = SECTION.exec(line);
    if (header) {
      found.push({ start: header[1], maxTransfers: Number(header[2]), paths: new Map() });
    } else if (found.length > 0 && line !== "") {
      const [station, transfers, minutes, rides, , , ...rest] = line.split("\t");
      const paths = found.at(-1).paths;
      if (!paths.has(station)) paths.set(station, []);
      paths.get(station).push({ transfers: Number(transfers), minutes: Number(minutes),
        estimated: rest[0] === "estimated", frequency: rest.at(-1), rides });
    }
  }
  return found;
}

/** How often a station is reached (#421), as the snapshot writes it. */
function frequencyOf({ days = 0, departures = 0, coveredDays = 0 }) {
  return `${days} days ${departures} departures ${coveredDays} covered`;
}

/** How the engine's search differs from the stations the server's stream shows; undefined if it doesn't. */
function searchDiff({ start, maxTransfers, paths }, maxJourneyMinutes, networkMode, horizon, stations) {
  const name = `${networkMode} ${horizon} search from ${start} x${maxTransfers} within ${maxJourneyMinutes} min`;
  const shown = [];
  const total = engine.search(start, maxTransfers, MIN_WAIT_MINUTES, MAX_WAIT_MINUTES, networkMode, horizon,
      maxJourneyMinutes, rows => shown.push(...stationsOfRows(rows, stations)
          .map(({ stopId, transfers, totalDurationMinutes, estimatedOnly, ...station }) => ({
            id: stopId, transfers, minutes: totalDurationMinutes, estimated: estimatedOnly === true,
            frequency: frequencyOf(station)
          }))));
  const want = new Map([...paths].filter(([station]) => station !== start)
      .map(([station, stationPaths]) => [station, stationPaths.find(path => path.minutes <= maxJourneyMinutes)])
      .filter(([, path]) => path));
  if (shown.length !== want.size || total !== want.size) {
    return `${name}: ${shown.length} stations shown, ${total} counted, ${want.size} expected`;
  }
  for (const { id, ...station } of shown) {
    if (!want.has(id)) return `${name}: ${id} shown twice or not by the server`;
    const rides = JSON.parse(engine.rides(id))
        .map(ride => `${ride.trip} ${ride.boardEvent} ${ride.alightEvent}`).join(" | ");
    const { frequency, ...path } = want.get(id);
    // The snapshot's searches had no limit, which leaves out some of the journeys counted
    const ofNoLimit = maxJourneyMinutes === NO_JOURNEY_LIMIT_MINUTES;
    const [server, browser] = [{ ...path, frequency: ofNoLimit ? frequency : station.frequency }, { ...station, rides }]
        .map(({ transfers, minutes, estimated, frequency, rides }) =>
            JSON.stringify({ transfers, minutes, estimated, frequency, rides }));
    if (browser !== server) return `${name}: ${id}\n  server  ${server}\n  browser ${browser}`;
    want.delete(id);
  }
  return undefined;
}
