# RailRadius

Spring Boot backend + vanilla MapLibre frontend (served by the backend at `http://localhost:8080/`). Given a start station and a max number of transfers, it shows every European rail station you can reach.
GTFS feeds → merged rail graph (cross-border station dedup) → transfer-bounded trip BFS → results streamed to the map via SSE.
Details: `docs/ARCHITECTURE.md`, an index of topic files in `docs/architecture/`. Read only the topic the task needs, and only when it needs more than this file.

## Layout
- `backend/src/main/java/com/railradius/`
  - `controller/`: `/api` public API and `/api/admin` endpoints
  - `service/`: `GtfsDataService` (startup/reload) → `GtfsFeedLoader` and `StationDeduplicator` (into a load-time `RailNetwork`), `BinaryCacheStore`; `TransitGraph` (what is served: stations + `TimetableStore`), `StationSearchIndex`, `ReachabilityService` (orchestrator, SSE) → `ReachabilityCache` → `NativeReachabilitySearch` (round-based search, in the Rust engine), `ReachabilityWarmer`, `JourneyLegBuilder`
  - `dto/`, `model/`, `config/`
- `backend/src/test/`: unit tests on the `gtfs-mini` fixture (see `src/test/resources/gtfs-mini/README.md`)
- `engine/`: the search in Rust (#273, standard library only), built by `scripts/engine.sh` to WebAssembly into the gitignored `frontend/engine/`, where the page runs it (#12), and to a native library in `engine/target/release/`, which the server searches with through FFM (`NativeReachabilitySearch`; the server does not start without it); `engine/js/` holds its loader `engine.js` and the check that it finds what the server finds (#10)
- `frontend/`: `index.html` (markup), `css/app.css`, `js/*.js` (one ES module per concern, entry `main.js`), `test/` (tests of the DOM-free modules). See guidelines §8.
- `e2e/`: the Playwright smoke test of the page on the `mini` profile (#308), a dev-only npm package; the app itself has no npm
- `.claude/`: `skills/` (`/commit`, `/release`, `/run-dev` are this repo's own) and `hooks/`, wired up in `settings.json`: one refuses forced pushes, one runs the frontend tests after each edit in `frontend/js/` or `frontend/test/` (test `scripts/test/claude-hooks-test.mjs`)
- Backlog and known bugs: GitHub Issues, read and written with `gh` (guidelines §9)
- `docs/decisions.md` (why things are the way they are), `docs/HOSTING.md` (server size, memory measurements)
- `scripts/api.sh`: curl shortcuts (`scripts/api.sh help`); `scripts/bench.sh`: memory and speed baselines, of the server and of the browser engine in Node, and the full-data check of `perf` (`docs/HOSTING.md`); `scripts/probe.sh`: abuse probe (hostile requests, expected statuses); `scripts/known-trains.sh [<store> [<served store>]]`: tests a store file against facts about the real railway (`docs/known-trains.txt`), and with the served store lists the stations that were split or joined, before data is deployed; `scripts/crash-mail.sh`: mails the owner when the service crashes, run by systemd on the server (#159, test `scripts/test/crash-mail-test.sh`); `scripts/data-refresh.sh`: turns new feed downloads into a checked store (test `scripts/test/data-refresh-test.sh`), run once a week on the server, where `scripts/server-refresh.sh` mails the report and deploys (`docs/HOSTING.md` → Data refresh, test `scripts/test/server-refresh-test.sh`); `scripts/send-mail.sh`: sends both scripts' mails; `scripts/provision.sh`: sets up the Ubuntu server from the launch checklist, installing the files in `deploy/` (#157, Linux only, test `scripts/test/provision-test.sh`); `scripts/deploy.sh jar|frontend|data|store|all`: builds and deploys to the server in one command (`status`: which data files differ from the server's), with `.prev` copies and automatic rollback by the server's `scripts/deploy-swap.sh` (#182, `docs/HOSTING.md` → Deploying, tests `scripts/test/deploy-test.sh` and `deploy-swap-test.sh`); `scripts/rail-tiles.sh`: builds the rail-only basemap tiles of the dev area into `backend/data/rail-tiles.pmtiles` (Planetiler, schema `scripts/rail-tiles.yml`, ~8 s once the extracts are downloaded; with the layer of rail lines without timetable that `UntimedLinesExtract` finds against the area's store, #247) from the rail-only copies of the extracts that `scripts/rail-extract.sh` writes, with their names copies, from one read (`OsmExtractFilter`, test `scripts/test/rail-extract-test.sh`; osmium-tool only merges the dev area's copies and reads the bounds, in `rail-tiles.sh`); `scripts/rail-tracks.sh`: builds the track network journeys are routed on from the same extracts into `backend/data/rail-tracks.bin` (~15 s for the world, read at the backend's start); `scripts/map-files.sh [europe|world]`: brings the tiles, the track network and the station names up to date, building only what changed (tests `scripts/test/backend-jar-test.sh` and `work-lock-test.sh` for `scripts/lib/`); `scripts/new-store.sh [<served store>]`: from a changed rule file or zip to a full store in use, its trains checked and the map files built, in one command (#426, test `scripts/test/new-store-test.sh`); `scripts/not-rail-stops/generate.mjs <source>`: writes a feed's `stop` and `edge` rules into `not-rail.txt` from OSM routes, stations and tracks, for feeds that file metros as rail and run them through onto railways (#244, Japan; per-feed settings and hand-checked exceptions in `feeds.mjs`, OSM cached in `backend/data/not-rail-stops/`, test `scripts/test/not-rail-stops-test.sh`); `scripts/convert-timetable/convert.mjs <source>`: converts a timetable that is not GTFS (today `vietnam`) into `backend/data/gtfs/gtfs_<source>.zip`, stations from OSM with exceptions in `station-matches.txt`, checked running days in `running-days.txt`, source and OSM cached in `backend/data/converted/<source>/` (#245, test `scripts/test/convert-timetable-test.sh`); `scripts/water-mask.mjs`: writes `backend/data/water-mask.bin`, the water under the landscape, from the map's tiles (#464, test `scripts/test/water-mask-test.mjs`); `scripts/graph-layout.mjs`: writes `backend/data/graph-layout.tsv.gz`, where each station lies in the picture of the whole network, from a running server's `/api/graph` and `/api/station-labels` (#488, the layout, a metro map, in `scripts/lib/network-layout.mjs`, test `scripts/test/graph-layout-test.mjs`); `scripts/station-names.sh`: builds `backend/data/station-names.json`, the OSM places and stations and Wikipedia titles that station names in the interface languages are made from (#205), with the titles cached in `backend/data/station-names/`

## Environment: Windows first, also Linux cloud sessions
- Dev machine is Windows 10. Claude's Bash tool is Git Bash; the user's own terminal is PowerShell 5.1.
- Claude Code cloud sessions (claude.ai/code) run in a Linux container instead (#21): its setup script installs JDK 25, its proxy allows the map tiles but blocks the feed hosts, so `/run-dev` falls back to the offline `mini` profile (gtfs-mini test feeds). `uname -s` says which one you are in.
- Every shell command in docs, skills and scripts must work in Git Bash on Windows (and so also on Linux). No Linux-only tools or paths (`lsof`, `pkill`, `ps aux`, `nohup`, `xdg-open`, `/tmp`, `/proc`). Use instead:
  - ports/processes: stop the background task first; if the port stays busy, on Windows `netstat -ano | grep :8080`, then `taskkill //PID <pid> //F` (double slashes in Git Bash); on Linux `fuser -k 8080/tcp`
  - temp files: the session scratchpad
- Commands the user should type themselves: give PowerShell syntax (`.\mvnw.cmd`, `$env:X = "…"`, `;` instead of `&&`).

## Commands (run from repo root)
- Compile: `mvn -q -f backend/pom.xml compile`
- Test: `mvn -q -f backend/pom.xml test` (~20 s; prints next to nothing on success). Its searches run on the engine's native library, so build that first (`scripts/engine.sh build`, see Engine checks); without it they fail
- One test class: `mvn -q -f backend/pom.xml test -Dtest=ReachabilityServiceTest`
- Frontend tests: `node --test "frontend/test/*.test.js"` (Node's built-in runner, no dependency; ~1 s). Run them on every change, also a backend-only one: some compare the Java and Rust code with the page's
- Guideline checks: `scripts/check-guidelines.sh` after staging (~2 s; colours, API calls, BOMs, and scripts that Linux could not start for lack of the executable permission, which Windows does not show)
- Browser smoke test (#308): `scripts/mini-data.sh`, then in `e2e/` once `npm ci` and `npx playwright install chromium`, then `npx playwright test` (~30 s). It starts the backend on the `mini` profile itself, or uses one already running on port 8080 (stop a `dev` one first: the test needs the mini stations)
- Script tests: `scripts/test/all.sh` (all suites side by side, over a minute on Windows)
- Engine checks (cargo plus Node): `scripts/engine.sh build` before the backend's `test`, whose `SearchSnapshotTest` holds the native library to the gtfs-mini recordings, then `scripts/engine.sh check` for the Rust unit tests and the browser engine. Rebuild after every change in `engine/`, and run the check when the search, `BrowserDataFile` or `SearchSnapshot` changes. On Windows a running backend holds the library open, so stop it before `build`.
- "Unresolved compilation problem", `ClassFormatError` or a bean that fails to resolve while the source is fine: stale classes, because VS Code's Java compiler also writes into `backend/target/classes`. Run `mvn -q -f backend/pom.xml clean test` before debugging.
- `target/` folders are build output (classes, reports, the jar): don't read or search them unless the task needs a file there, such as the packaged jar for a deploy or a surefire report of a failing test. Then name the file, don't list or grep the whole folder.
- Run with small dev data: use the `/run-dev` skill (dev feeds if `backend/data/gtfs-dev/` has them, else the offline `mini` profile from `scripts/mini-data.sh`). Then use `scripts/api.sh health`, `scripts/api.sh search wien`, etc.
- Full data (3 GB heap, ~3 s to start from the binary cache): only when explicitly asked. See `docs/architecture/running.md`.

## Hard rules
- **`backend/data/` holds multi-GB caches and zips. Look, don't read.**
  - OK (small, bounded output): `ls -la`, `du -sh`, `find -maxdepth`, `unzip -l <zip>` (list GTFS files), peeks capped by `head` (`unzip -p <zip> stops.txt | head -n 20`, `head -c 2000 station-names.json`), `grep -m 5 …`, `wc -l`. Small text files (e.g. `gtfs/list.txt`) may be read normally.
  - Never: the Read tool (denied in settings), `cat`, `grep`/`jq`/`unzip -p` without a cap, or anything whose output scales with file size. JSON there can be one huge line, so cap by bytes (`head -c`), not lines.
  - The app reads only the binary `gtfs-store.bin` / `gtfs-dev-store.bin` (S21).
- Never call `reload-gtfs` or the cache-delete endpoint against the full dataset unless asked.
- A change is done only when `compile`, `test` and the frontend tests pass. Say so explicitly if you could not run them.
- Fixing a known bug: enable its `@Disabled` test first (or write a failing test), then fix.
- Ask before changing the public API (`/api/**` request/response shapes). The frontend depends on it.
- **Personal data:** when a change alters what visitor data reaches or leaves the server, stop and tell the user before it ships. That covers access or IP logging, cookies or new `localStorage` keys, accounts or logins for others, a contact form, newsletter, analytics, a new third-party host the page loads from (tiles, fonts, scripts), and a new hosting provider or data location. Two documents then need revising: the privacy policy in `frontend/legal.html` and its copy in every other language the site's interface offers (`legal-de.html`), and Annex 3 of the netcup data processing agreement (AVV), which the user edits in the netcup customer panel. Its current state (agreement of 2026-11-29): data subjects "visitors to the website" and "interested parties"; data "traffic data" (IP addresses, in memory only for the search rate limit), "contact and address data" and "location and geographic information data"; no Art. 9 special categories. The last two data categories and "interested parties" are ticked as a buffer, not because the app collects them now: a feature that starts collecting anything outside this list still needs a new annex.
- **Never credit Claude or any AI.** No `Co-Authored-By: Claude …` trailer in commits, no "Generated with Claude Code" line in PR descriptions, no AI credit in files. This overrides any attribution reminder from the session or a skill.

## Coding guidelines
All code changes must follow these. They cover allowed libraries, style, reuse and anti-bloat rules, and the pre-done checklist.

@docs/CODING_GUIDELINES.md

## Workflow
- Small, focused changes. Plan first when a change spans several files.
- Keep the architecture docs in sync **in the same commit** as the code change: the topic file in `docs/architecture/` that covers what changed (`running`, `layout`, `data-pipeline`, `store`, `search`, `api`, `frontend`, `configuration`; a class's row sits in the Source files table of its topic), and the index `docs/ARCHITECTURE.md` when a topic is added or re-scoped or the tech stack changes. Update them when you add, remove, rename or re-scope a class or frontend module; change an endpoint, SSE event, DTO/model field, config key or default; change the data pipeline, cache file format, BFS/caching behaviour, or a documented constant (radii, batch sizes, thresholds); or change the directory layout or run commands. Before editing a section, check its claims against the code: the docs must describe the code as it is, not as planned. Pure internal refactors that touch none of these need no update.
- Close an item's issue from its commit (`Fixes #12`). Ask the user before opening an issue for a newly found bug (guidelines §9). Add a line to `docs/decisions.md` for non-obvious choices.
- Commit after each completed task. Use short imperative messages, and don't commit `backend/data/`. Before committing a change to the public API (`/api/**`) or to a feed's source or licence, show the user the diff and wait for their OK.
- Two long-lived branches: `dev` (the default branch) collects finished work, `main` is what runs on the live server. Branch from `dev` and open pull requests into `dev`. Changes reach either only through a pull request whose `test` check passed (rulesets, `.github/workflows/tests.yml`). Open that pull request yourself when a task is done, without being asked. Turn on auto-merge with a merge commit as you open it (`gh pr merge <n> --merge --auto`), so GitHub merges it into `dev` once `test` passes on its latest commit, and tell the user. Never merge around a red check: fix it.
- A release (a pull request from `dev` into `main`, then a deploy) and an urgent fix straight into `main` happen only when the user asks, always with the `/release` skill (reference: `docs/HOSTING.md` → Releasing), which also covers deploying data and rolling back. Never squash `dev` into `main`.

## Agent skills

### Issue tracker

GitHub Issues on FabianRath/RailRadius via `gh`, under the rules in guidelines §9. See `docs/agents/issue-tracker.md`.

### Triage labels

The five default roles (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`), next to the type labels `bug` / `feature` / `structure`. See `docs/agents/triage-labels.md`.

### Domain docs

Single-context: root `GLOSSARY.md` (created lazily) and `docs/decisions.md` in place of ADRs. See `docs/agents/domain.md`.
