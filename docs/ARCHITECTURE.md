# RailRadius — Architecture

_Read the architecture docs only when you need detail beyond CLAUDE.md, and then only the topic the task needs._
_They describe the code as it is now. Update the topic a change touches in the same commit (see CLAUDE.md → Workflow). Each file carries its own reviewed date: bump it after a full check of that file against the code._

## Topics

| File | What it covers |
|---|---|
| [running.md](architecture/running.md) | Starting the app on full, dev and offline data, building the data files (rail tiles, track network, station names), fresh checkouts, data refresh, the search oracle |
| [layout.md](architecture/layout.md) | The directory tree: repo root, scripts, backend resources, the gitignored `backend/data/` |
| [data-pipeline.md](architecture/data-pipeline.md) | Loading the GTFS zips into the merged rail network: feed parsing, rail filtering, station sanity, within-country and cross-border dedup, overrides; the feed update center and alerts; the landscape's files built after a load |
| [store.md](architecture/store.md) | What is served: the startup from the binary cache, `TransitGraph`, the `TimetableStore`, the browser data files, rail tiles, track network and station name sources |
| [search.md](architecture/search.md) | The round-based search, admission and caching, streaming, journeys and running days, the network reach, the search semantics contract |
| [api.md](architecture/api.md) | The REST endpoints (public, rail tiles, admin), the request guards and filters, the actuator's meters, the DTOs |
| [frontend.md](architecture/frontend.md) | The page's files, the ES modules, the landscape page and the graph page |
| [configuration.md](architecture/configuration.md) | The `railradius.*` config keys and their defaults, the profiles |

Each backend class has its row in the Source files table of its topic (running, data pipeline, store, search, API); the frontend modules are in `frontend.md`. A new class goes into the table of the topic it serves.

## Purpose

RailRadius answers the question **"Where can I get by train from station X with at most N transfers?"** across Europe.

It loads GTFS timetable feeds of many countries, most of them in Europe, keeps only **rail** routes, merges them into one network (with cross-border station deduplication) and lays its trips out as flat arrays (`TimetableStore`). It then runs a transfer-bounded, round-based search from a start station. The result is every reachable station with transfer count, total duration, path, and a leg-by-leg itinerary (train legs and transfer waits). The browser frontend (`frontend/`, served by the backend at `http://localhost:8080/`) draws the results on a MapLibre map drawn from the server's own tiles and letters, and searches in the browser with the engine where it can (`/api/browser-data`), else receives stations live from the server via Server-Sent Events (the network reach always).

## Tech stack

- Java 25 (JDK 25 required to build), Spring Boot 4.2.1 (`spring-boot-starter-webmvc`, actuator, `spring-boot-starter-mail` for the feed alert mail). Virtual threads are on (`spring.threads.virtual.enabled`): SSE streams run on Spring's task executor (`applicationTaskExecutor`, named explicitly because `@EnableScheduling` adds a task scheduler of the same type).
- Lombok (`@Data`, `@Builder`, `@Slf4j`, `@RequiredArgsConstructor`)
- Caffeine for the in-memory search result cache (`ReachabilityCache`)
- GTFS CSV parsing is hand-written (no GTFS library).
- Jackson 3 (`tools.jackson`, from Spring Boot) for JSON; the data cache is a hand-written binary file (`BinaryBlocks`)
- Maven (wrapper `mvnw` / `mvnw.cmd`). Tests use JUnit 5 + AssertJ.
- Frontend tests: Node's built-in runner on the DOM-free modules, `node --test "frontend/test/*.test.js"` from the repo root (no `package.json`, no dependency).
- GitHub Actions: `.github/workflows/tests.yml` runs every test on each pull request into `main`, `dev` or `perf` and each push to them (Java 25, Node 22, the Maven wrapper), in jobs side by side. `backend` builds the Rust engine (with the runner's Rust and its `wasm32-wasip1-threads` target), runs the backend tests, which search with its native library, beside the engine's unit tests, then the browser engine check and the guideline checks, and keeps the Linux library as the artifact `engine-linux-x86_64` (90 days) for `scripts/deploy.sh jar`; `smoke` runs the browser smoke test in three parts on three machines, each with an engine built there; `scripts` runs the frontend tests and the script suites (`scripts/test/all.sh`). The last job passes only when all of them did: on a pull request it is the check `test`, which the branch rules require, on other runs `test-branch`; `dependency-submission.yml` sends the backend's Maven tree to the dependency graph when `backend/pom.xml` changes; `.github/dependabot.yml` opens one grouped PR a month for new action versions (#158).
- Search engine in Rust (#7, #273): `engine/`, a Rust crate with no crates beyond the standard library (decisions.md), is the search with times (the network reach, which has none, is Java: `NetworkReachSearch`). `scripts/engine.sh build` makes it the WebAssembly the page runs and the native library the server needs to start; modules and bindings in [search](architecture/search.md) → Engine modules.
