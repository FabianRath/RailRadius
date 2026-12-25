// The build check (#10): the browser engine must find exactly what the server finds. For every gtfs-mini feed
// combination and each of its regions (#258), the backend's BrowserDataFileTest leaves the region's browser file
// (<combination>.<region>.bin), the server's search snapshot from the region's stations (<combination>.<region>.txt,
// strict: rides as store positions within the region) and its same-result snapshot
// (<combination>.<region>.same-result.txt, #32) in one directory, and both again for the theoretical network
// (<combination>.<region>.theoretical.txt and .theoretical.same-result.txt, #280) and for the live one over the whole
// timetable (.all, #274). This searches each file in the compiled engine in each network mode and horizon and compares
// line by line in both snapshot modes. Then it runs each snapshot's
// searches as the page does (search, rides, #12) and checks they show what the server's stream shows: each station
// once, with its first path within the max journey time.
// Usage: node check.mjs <engine dir> <check dir>
import { readFileSync, readdirSync } from "node:fs";
import { join, resolve } from "node:path";
import { pathToFileURL } from "node:url";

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
// The numbers per station of searchRows
const ROW_LENGTH = 4;
// No limit (the largest int), and one that leaves out some paths
const MAX_JOURNEY_MINUTES = [2147483647, 60];
// A snapshot's searches from a start raise the transfer count one by one, so each goes on from the one before
// (#187). After this count's, the engine runs the rest while idle, as the page lets it, and cuts the higher ones from
// the finished search
const IDLE_AFTER_TRANSFERS = 2;

const [engineDir, checkDir] = process.argv.slice(2).map(dir => resolve(dir));
const { load } = await import(pathToFileURL(join(engineDir, "engine.js")).href);
const engine = (await load(readFileSync(join(engineDir, "search.wasm")))).exports;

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
    const wantSameResult = readFileSync(join(checkDir, `${combination}${infix}.same-result.txt`), "utf8")
        .split("\n");
    // The snapshot pins today, which decides the running days
    engine.load(new Int8Array(readFileSync(join(checkDir, `${combination}.bin`))),
        want[0].slice(TODAY_PREFIX.length));
    const diff = snapshotDiff(want, false, mode, horizon) ?? snapshotDiff(wantSameResult, true, mode, horizon)
        ?? sections(want).map(section => sectionDiff(section, mode, horizon)).find(found => found);
    if (diff) {
      failures++;
      console.log(`DIFF ${combination} ${mode} ${horizon}: ${diff}`);
    } else {
      console.log(`OK   ${combination} ${mode} ${horizon}: ${want.length} lines`);
    }
  }
}
console.log(failures === 0 ? "The browser engine finds what the server finds"
    : `${failures} of ${combinations.length * NETWORK_MODES.length} combinations and modes differ`);
process.exit(failures === 0 ? 0 : 1);

/** The first line where the engine's snapshot in a mode and horizon differs from the wanted one; undefined if none. */
function snapshotDiff(want, sameResult, networkMode, horizon) {
  const got = engine.snapshot(sameResult, networkMode, horizon).split("\n");
  const firstDiff = want.findIndex((line, i) => line !== got[i]);
  if (firstDiff < 0 && got.length === want.length) return undefined;
  const at = firstDiff < 0 ? Math.min(want.length, got.length) : firstDiff;
  const mode = sameResult ? "same result" : "strict";
  return `${mode}, line ${at + 1} of ${want.length}\n  server  ${want[at]}\n  browser ${got[at]}`;
}

/** Each search of a snapshot: start, max transfers and per station its paths, fewest transfers first. */
function sections(lines) {
  const found = [];
  for (const line of lines) {
    const header = SECTION.exec(line);
    if (header) {
      found.push({ start: header[1], maxTransfers: Number(header[2]), paths: new Map() });
    } else if (found.length > 0 && line !== "") {
      const [station, transfers, minutes, rides] = line.split("\t");
      const paths = found.at(-1).paths;
      if (!paths.has(station)) paths.set(station, []);
      paths.get(station).push({ transfers: Number(transfers), minutes: Number(minutes), rides });
    }
  }
  return found;
}

/** How the engine's searches of a section differ from the server's, at each journey limit; undefined if they don't. */
function sectionDiff(section, networkMode, horizon) {
  const diff = MAX_JOURNEY_MINUTES.map(limit => searchDiff(section, limit, networkMode, horizon))
      .find(found => found);
  if (section.maxTransfers === IDLE_AFTER_TRANSFERS) {
    while (engine.continueSearch()) {
      // Each call runs one round
    }
  }
  return diff;
}

/** The stations a search shows, from the rows of numbers the page takes them as. */
function searchedStations(...query) {
  const stations = JSON.parse(engine.stations());
  const shown = [];
  engine.searchRows(...query, rows => {
    for (let i = 0; i < rows.length; i += ROW_LENGTH) {
      shown.push([stations[rows[i]].stopId, rows[i + 1], rows[i + 2], rows[i + 3] === 1]);
    }
  });
  return shown;
}

/** How the engine's search differs from the stations the server's stream shows; undefined if it doesn't. */
function searchDiff({ start, maxTransfers, paths }, maxJourneyMinutes, networkMode, horizon) {
  const name = `${networkMode} ${horizon} search from ${start} x${maxTransfers} within ${maxJourneyMinutes} min`;
  const query = [start, maxTransfers, MIN_WAIT_MINUTES, MAX_WAIT_MINUTES, networkMode, horizon, maxJourneyMinutes];
  const shown = [];
  const total = engine.search(...query, json => shown.push(...JSON.parse(json)));
  const inJson = shown.map(station => [station.stopId, station.transfers, station.totalDurationMinutes,
    station.estimatedOnly === true]);
  // Searched again, a search answers from what it holds, in another order than round by round
  if (JSON.stringify(searchedStations(...query).sort()) !== JSON.stringify(inJson.sort())) {
    return `${name}: the rows show other stations than the JSON`;
  }
  const want = new Map([...paths].filter(([station]) => station !== start)
      .map(([station, stationPaths]) => [station, stationPaths.find(path => path.minutes <= maxJourneyMinutes)])
      .filter(([, path]) => path));
  if (shown.length !== want.size || total !== want.size) {
    return `${name}: ${shown.length} stations shown, ${total} counted, ${want.size} expected`;
  }
  for (const station of shown) {
    const path = want.get(station.stopId);
    if (!path) return `${name}: ${station.stopId} shown twice or not by the server`;
    want.delete(station.stopId);
    const rides = JSON.parse(engine.rides(station.stopId))
        .map(ride => `${ride.trip} ${ride.boardEvent} ${ride.alightEvent}`).join(" | ");
    if (station.transfers !== path.transfers || station.totalDurationMinutes !== path.minutes || rides !== path.rides) {
      return `${name}: ${station.stopId}\n  server  ${path.transfers} ${path.minutes} ${path.rides}`
          + `\n  browser ${station.transfers} ${station.totalDurationMinutes} ${rides}`;
    }
  }
  return undefined;
}
