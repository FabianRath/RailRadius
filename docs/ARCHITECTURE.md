# RailRadius — Architecture

_Read the architecture docs only when you need detail beyond CLAUDE.md, and then only the topic the task needs._
_They describe the code as it is now. Update the topic a change touches in the same commit (see CLAUDE.md → Workflow). Each file carries its own reviewed date: bump it after a full check of that file against the code._

## Topics

| File | What it covers |
|---|---|
| [running.md](architecture/running.md) | Starting the app on full, dev and offline data, building the data files (rail tiles, track network, station names), fresh checkouts, data refresh, the search oracle |
| [layout.md](architecture/layout.md) | The directory tree: repo root, scripts, backend resources, the gitignored `backend/data/` |
| [data-pipeline.md](architecture/data-pipeline.md) | Loading the GTFS zips into the merged rail network: feed parsing, rail filtering, station sanity, within-country and cross-border dedup, overrides; the feed update center and alerts |
| [store.md](architecture/store.md) | What is served: the startup from the binary cache, `TransitGraph`, the `TimetableStore`, the browser data files, rail tiles, track network and station name sources |
| [search.md](architecture/search.md) | The round-based search, admission and caching, streaming, journeys and running days, the network reach, the search semantics contract |
| [api.md](architecture/api.md) | The REST endpoints (public, rail tiles, admin), the request guards and filters, the DTOs |
| [frontend.md](architecture/frontend.md) | The page's files, the ES modules, the admin network graph |
| [configuration.md](architecture/configuration.md) | The `railradius.*` config keys and their defaults, the profiles |

Each backend class has its row in the Source files table of its topic (running, data pipeline, store, search, API); the frontend modules are in `frontend.md`. A new class goes into the table of the topic it serves.

## Purpose

RailRadius answers the question **"Where can I get by train from station X with at most N transfers?"** across Europe.

It loads GTFS timetable feeds for ~25 European countries, keeps only **rail** routes, merges them into one network (with cross-border station deduplication) and lays its trips out as flat arrays (`TimetableStore`). It then runs a transfer-bounded, round-based search from a start station. The result is every reachable station with transfer count, total duration, path, and a leg-by-leg itinerary (train legs and transfer waits). The browser frontend (`frontend/`, served by the backend at `http://localhost:8080/`) draws the results on a MapLibre map with a reduced, recoloured OpenFreeMap style and receives stations live via Server-Sent Events.

## Tech stack

- Java 25 (JDK 25 required to build), Spring Boot 4.2.1 (`spring-boot-starter-webmvc`, actuator). Virtual threads are on (`spring.threads.virtual.enabled`): SSE streams run on Spring's task executor (`applicationTaskExecutor`, named explicitly because `@EnableScheduling` adds a task scheduler of the same type).
- Lombok (`@Data`, `@Builder`, `@Slf4j`, `@RequiredArgsConstructor`)
- Caffeine for the in-memory search result cache (`ReachabilityCache`)
- GTFS CSV parsing is hand-written (no GTFS library).
- Jackson 3 (`tools.jackson`, from Spring Boot) for the country borders GeoJSON; the data cache is a hand-written binary file (`BinaryBlocks`)
- Maven (wrapper `mvnw` / `mvnw.cmd`). Tests use JUnit 5 + AssertJ.
- Frontend tests: Node's built-in runner on the DOM-free modules, `node --test "frontend/test/*.test.js"` from the repo root (no `package.json`, no dependency).
- GitHub Actions: `.github/workflows/tests.yml` runs the backend tests, the browser engine check and the frontend tests (Java 25, Node 22) on each pull request into `main`, `dev` or `perf` and each push to them, with the Maven wrapper; `dependency-submission.yml` sends the backend's Maven tree to the dependency graph when `backend/pom.xml` changes; `.github/dependabot.yml` opens one grouped PR a month for new action versions (#158).
- Browser engine (#7): `browser-engine/`, a second Maven module, compiles the backend's search with TeaVM 0.17 to WebAssembly (Wasm GC, decisions.md #8) into `frontend/engine/` (gitignored; `search.wasm` and TeaVM's loader `wasm-gc-module-runtime.js`, unpacked from `teavm-core`), where the page loads it (#12); without that build the page searches on the server. An existing checkout needs `mvn -f browser-engine/pom.xml clean verify` once, since the loader's unpack marker sits in `target/`. It copies `backend/target/classes` and compiles its own stand-ins for the classes a browser can't run: `Parallel` (sequential: one thread), `BinaryBlocks` (only the reader, from the downloaded bytes), `SearchRefusal` (no Spring parent), plus an slf4j stub (WARN and ERROR to the console) and the `StringJoiner` and `ConcurrentLinkedQueue` that TeaVM's class library lacks. `BrowserEngine` is its entry: `load(file, today)` serves an unzipped `BrowserDataFile` of one region, dropping the one loaded before first, so two regions are never in memory at once (#258); `search(start, maxTransfers, minWait, maxWait, mode, horizon, maxJourneyMinutes, onRound)` searches like the stream in the mode (`live` or `theoretical`, #280; the file's trip bytes say which trips are theoretical; the network reach, #281, is searched on the server only) and over the horizon (`4w` or `all`, #274; the file holds the exact days, so both horizons work out their masks from it), handing each round's newly shown stations to `onRound` as JSON in `ReachableStationSummary`'s shape (`ShownStations`, `BrowserJson`) and answering the total. It keeps the search open up to `SearchOptions.MAX_TRANSFERS` (#187): a search that differs only in its transfer count shows the rounds that ran already at once and runs only the missing ones, or is cut from the finished result (`withMaxTransfers`); `continueSearch()` runs one more round of the last search without showing it, true while rounds are left; `rides(station)` gives the rides of the path the last search showed there as `ride-journey`'s `rides`; `snapshot(sameResult, mode, horizon)` is the oracle below in the mode and horizon, rides in store positions (strict) or as stations and times (same result).
