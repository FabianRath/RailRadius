// The build check (#10): the browser engine must show exactly what the server shows. For every gtfs-mini feed
// combination and each of its regions (#258), the backend's BrowserDataFileTest leaves the region's browser file
// (<combination>.<region>.bin) and the server's search snapshot from the region's stations (<combination>.<region>.txt,
// rides as store positions within the region) in one directory, and the snapshot again for the theoretical network
// (<combination>.<region>.theoretical.txt, #280) and for the live one over the whole timetable (.all, #274). This runs
// each snapshot's searches in the compiled engine as the page does (search, rides, #12), in each network mode and
// horizon, and checks they show each station once, with the rides of its first path within the max journey time.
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

const [engineDir, checkDir] = process.argv.slice(2).map(dir => resolve(dir));
const { load } = await import(pathToFileURL(join(engineDir, "engine.js")).href);
const { exports: engine } = await load(readFileSync(join(engineDir, "search.wasm")),
    { startHelper: startNodeHelper(engineDir) });

const combinations = readdirSync(checkDir).filter(name => name.endsWith(".bin"))
    .map(name => name.slice(0, -".bin".length)).sort();
if (combinations.length === 0) {
  console.error(`Nothing to check in ${checkDir}: run the backend tests first`);
  process.exit(1);
}
let failures = 0;
for (const combination of combinations) {
  for (const { mode, horizon, infix } of NETWORK_MODES) {
    const want = readFileSync(join(checkDir, `${combination}${infix}.txt`), "utf8").split("\n");
    // The snapshot pins today, which decides the running days
    engine.load(new Int8Array(readFileSync(join(checkDir, `${combination}.bin`))),
        want[0].slice(TODAY_PREFIX.length));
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
      console.log(`DIFF ${combination} ${mode} ${horizon}: ${diff}`);
    } else {
      console.log(`OK   ${combination} ${mode} ${horizon}: ${want.length} lines`);
    }
  }
}
console.log(failures === 0 ? "The browser engine shows what the server shows"
    : `${failures} of ${combinations.length * NETWORK_MODES.length} combinations and modes differ`);
process.exit(failures === 0 ? 0 : 1);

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
