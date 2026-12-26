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
- GitHub Actions: `.github/workflows/tests.yml` runs every test on each pull request into `main`, `dev` or `perf` and each push to them (Java 25, Node 22, the Maven wrapper), in jobs side by side. `backend` builds the Rust engine (with the runner's Rust and its `wasm32-unknown-unknown` target), runs the backend tests, which search with its native library, then the browser engine check and the guideline checks, and keeps the Linux library as the artifact `engine-linux-x86_64` (90 days) for `scripts/deploy.sh jar`; `smoke` runs the browser smoke test in two parts on two machines, each with an engine built there; `scripts` runs the frontend tests and the script suites (`scripts/test/all.sh`). The last job passes only when all of them did: on a pull request it is the check `test`, which the branch rules require, on other runs `test-branch`; `dependency-submission.yml` sends the backend's Maven tree to the dependency graph when `backend/pom.xml` changes; `.github/dependabot.yml` opens one grouped PR a month for new action versions (#158).
- Search engine in Rust (#7, #273): `engine/`, a Rust crate with no crates beyond the standard library (decisions.md), is the search: the days (`days.rs`), times (`time.rs`) and rounds (`search/`; [search](architecture/search.md) → Engine modules). For the browser there is the reader of its file (`data_file.rs`, `blocks.rs`), the stations' JSON (`stations.rs`) and the engine's state between requests (`engine.rs`), on one thread; for the server `native.rs`. `scripts/engine.sh build` compiles it to WebAssembly (`wasm32-unknown-unknown`, from `~/.cargo/bin` when cargo is not on the PATH) into `frontend/engine/` (gitignored; `search.wasm` and its loader `engine.js`, copied from `engine/js/`), where the page loads it (#12); without that build the page searches on the server. The loader passes strings and the file as UTF-8 and bytes through the module's memory (`wasm.rs`: `alloc`, the output buffer) and turns a refused call into an exception with the engine's message; a panic traps the module, after which every call throws, so the worker stops and the page searches on the server. `engine.js`'s exports: `load(file, today)` serves an unzipped `BrowserDataFile` of one region, dropping the one loaded before first, so two regions are never in memory at once (#258); `search(start, maxTransfers, minWait, maxWait, mode, horizon, maxJourneyMinutes, onRound)` searches like the stream in the mode (`live` or `theoretical`, #280; the file's trip bytes say which trips are theoretical; the network reach, #281, is searched on the server only) and over the horizon (`4w` or `all`, #274; the file holds the exact days, so both horizons work out their masks from it), handing each round's newly shown stations to `onRound` as four numbers each (its place in `stations()`, transfers, minutes, and 1 if its path is only estimated) and answering the total. A search with fewer changes than the last one, else the same, is cut from it; every other one starts from round 0, also with more changes. A search with 2 changes or more shows the direct stations first, from a search of its own, as it knows every change before its first minutes. `stations()` gives the region's stations as JSON; `rides(station)` the rides of the path the last search showed there as `ride-journey`'s `rides`.
  The same build makes it a native library too (`engine/target/release/`, with panics unwinding into errors where the WebAssembly aborts), which the server searches with, and without which it does not start, through Java 25's FFM API (`java.lang.foreign`, no JNI and no Java dependency): `native.rs` builds a timetable from the `TimetableStore`'s columns per mode, horizon and day and runs searches on it round by round, each answering with its result's columns, which become a `CompactResult` (`NativeEngine`, `NativeReachabilitySearch` in [search](architecture/search.md)).
