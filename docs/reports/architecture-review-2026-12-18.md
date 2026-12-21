# Architecture review: upgrade candidates (2026-12-18)

_A read-only review of `dev` at `e79fd14`, made on 2026-12-18. It records what could be upgraded or improved, with the evidence and the constraints, so another session can pick an item up without repeating the survey. It is not a backlog: work starts from a GitHub issue the owner has agreed to (`docs/CODING_GUIDELINES.md` §9). The numbers come from the commands at the end._

## Verdict

The core is sound: one immutable served graph swapped in one step (`TransitGraph`), a flat-array store, a round-based search whose results the snapshot oracles pin byte for byte, the same search compiled for the browser, and documentation that describes the code as it is. The candidates below sit at the edges: dependency currency, CI coverage, the untested browser side, three classes over the project's own size limit, and a few loading, operations and documentation items. None of them is a bug.

| # | Candidate | Value | Size | Needs |
|---|---|---|---|---|
| 1 | Spring Boot 4.0 → 4.2, TeaVM and MapLibre bumps | high, time-bound | S–M | nothing |
| 2 | Run the shell suites and guideline checks in CI | high | S | card `task_f218d688` proposed |
| 3 | Browser smoke test (Playwright) on the `mini` profile | high | M | owner: a dev dependency |
| 4 | Split `GtfsFeedLoader` | medium | M | card `task_e6e8b4aa` proposed |
| 5 | Offline build tools out of the server jar | medium | M | owner: module layout |
| 6 | Sub-packages for the flat `service` package | medium | L | owner: visibility trade-off |
| 7 | Typed configuration (`@ConfigurationProperties`) | low–medium | M | owner: guideline §4 change |
| 8 | `modulepreload` hints and immutable vendor caching | low–medium | S | nothing |
| 9 | Metrics endpoint behind the admin tunnel | medium | M | owner: Prometheus dependency |
| 10 | One-command data refresh | medium | M | nothing |
| 11 | Split `docs/ARCHITECTURE.md` by topic | medium | M | nothing |
| 12 | Version watch for the unmanaged dependencies | low | S | nothing |

Size: S one small pull request, M one focused pull request over several files, L several pull requests.

## 1. Dependencies (candidates 1 and 12)

**Spring Boot 4.0 leaves open-source support on 2026-12-31**, and `backend/pom.xml` inherits from `spring-boot-starter-parent` 4.0.10.

| Dependency | In use | Current on 2026-12-18 | Source |
|---|---|---|---|
| Spring Boot | 4.0.10 (`backend/pom.xml`) | 4.2.1; the 4.0 line ends at 4.0.11 | Maven Central metadata; endoflife.date: 4.0 EOL 2026-12-31, 4.1 EOL 2027-07-31, 4.2 EOL 2027-12-31 |
| TeaVM | 0.17.0 (`browser-engine/pom.xml`, `teavm.version`) | 0.17.1 | Maven Central metadata |
| MapLibre GL JS | 6.11.2 (`frontend/vendor/maplibre-gl/`, per `docs/ARCHITECTURE.md`) | 6.22.0 | npm registry |
| JUnit, AssertJ in `browser-engine/pom.xml` | 6.0.3 and 3.27.7, pinned by hand | what the new Boot parent manages | align after the Boot bump |

Suggested order:
1. Boot to 4.2.1: bump the parent, read the 4.1 and 4.2 release notes for breaking changes (Spring Framework, Jackson 3 and Tomcat lines), run `mvn -q -f backend/pom.xml clean test`, then the engine check `mvn -q -f browser-engine/pom.xml verify`, then `node --test "frontend/test/*.test.js"`, then `/run-dev` with `scripts/api.sh health`, `search` and `reach`.
2. TeaVM to 0.17.1 in `browser-engine/pom.xml`. The engine check proves the engine still finds what the server finds; a new engine changes `engineVersion` in `/api/browser-data`, which is by design (browsers fetch the new one).
3. MapLibre to 6.22.0: copy the four files and `LICENSE.txt` from the npm tarball into `frontend/vendor/maplibre-gl/`, then test the map by hand in Chrome (the testing rule): the dropped `CLUTTER_LAYERS`, the recolour on a theme switch, feature-state hover, the heatmap "areas", `snapToWholePixels`, the rail tiles source. Update the version in the Directory layout of `docs/ARCHITECTURE.md`.

**Nothing flags these.** Dependabot version updates are off for Maven by the decisions of 2026-11-24 and 2026-11-29, and the vendored frontend files have no manifest. Candidate 12: a dated line in `docs/HOSTING.md` → Releasing, "check Spring Boot, TeaVM, MapLibre, Planetiler and osmium-tool against upstream", or a quarterly reminder. Dependabot security alerts do cover the Maven tree through `dependency-submission.yml`.

## 2. CI and checks (candidate 2)

`.github/workflows/tests.yml` runs one job on `ubuntu-latest`: the backend's `mvnw test`, the browser engine's `verify`, `node --test`. Triggered by pull requests and pushes on `main`, `dev` and `perf`.

**Not run in CI: the seven shell suites under `scripts/test/`.** They test what keeps the server alive and run only by hand:

| Suite | Tests | Needs |
|---|---|---|
| `deploy-test.sh` | `scripts/deploy.sh` with stand-ins for mvn, ssh and scp | bash |
| `deploy-swap-test.sh` | the server-side swap and rollback | bash; the link checks need Linux |
| `provision-test.sh` | `scripts/provision.sh` in a fake root | bash |
| `crash-mail-test.sh` | the systemd crash mail | bash |
| `rail-extract-test.sh` | `scripts/rail-extract.sh` on an OSM fixture | osmium-tool, pinned 1.19.1 on the dev machine: check Ubuntu's apt version against the fixture and do not loosen the test |
| `convert-timetable-test.sh` | the Vietnam converter (#245) | Node, unzip, the JDK's `jar` |
| `not-rail-stops-test.sh` | the metro rule generator (#244) | Node, the JDK's `jar` |

**Not run in CI: the guideline checks.** `docs/CODING_GUIDELINES.md` §8 gives a grep for colour literals outside `css/tokens.css`; §2 says every backend call goes through `js/api.js` (true today, `js/engine-worker.js` being the one deliberate exception); the BOM rule is enforced only by the local commit hook. All three fit one small script under `scripts/` that must print nothing, run as a CI step.

**No code scanning.** `.github/workflows/` holds `tests.yml` and `dependency-submission.yml` only. GitHub's default CodeQL setup is free for a public repository and is a repository setting, not code: the owner turns it on.

Card `task_f218d688` ("Run the shell suites and guideline checks in CI", proposed on 2026-12-18, expires after a week) carries this section as its brief.

## 3. Test coverage (candidate 3)

What exists: about 580 backend test methods in 80 test classes on the `gtfs-mini` fixture, the search oracle (`SearchSnapshotTest`, its same-result mode, `BrowserDataFileTest`) and the engine check; 118 frontend tests in 15 files over the DOM-free modules.

**What has no automated test: the browser side that touches the DOM, the SSE stream over HTTP, the Web Worker and MapLibre.** Only the manual Chrome test covers these modules:

| Module | Lines |
|---|---|
| `js/map.js` | 570 |
| `js/station-details.js` | 294 |
| `js/browser-engine.js` | 266 |
| `js/reachability.js` | 262 |
| `js/query-form.js` | 196 |
| `js/result-list.js` | 134 |
| `js/search.js` | 110 |

The SSE stream is tested at the service level (`ReachabilityServiceTest` drives `calculateReachabilityStreaming` with an `SseEmitter`), not through HTTP; the only MockMvc tests are `AcceptLanguageLimitTest` and `StationLabelsEndpointTest`.

Suggestion: one Playwright smoke test against the `mini` profile (`scripts/mini-data.sh`, then the app with `-Dspring-boot.run.profiles=mini`), run as a CI job: open the page, search a station, see stations streamed, click one, see the journey panel, switch theme and language, open a deep link. The project has used Playwright's browsers by hand already (decision of 2026-11-24, the Firefox and WebKit check). Constraints: guidelines §1 allow no npm for the app, so a dev-only `package.json` outside `frontend/` (for example `e2e/`) is a new dependency: ask the owner, then a `decisions.md` line. The DOM-free rule stays; the smoke test complements the unit tests and does not replace them. A handful of scenarios keeps it fast and stable.

## 4. Size limits and structure (candidates 4 to 7)

### 4a. Three classes over the limit

Guidelines §3: classes about 400 lines at most, methods about 40.

| Class | Lines | Note |
|---|---|---|
| `service/GtfsFeedLoader.java` | 849 | `loadStopTimes` about 45 lines (from line 549), `addTrips` about 50 (from line 595) |
| `service/CompactTransferRound.java` | 487 | hot path of the search |
| `service/TimetableStore.java` | 472 | the store the search runs on |

`GtfsFeedLoader` has clean seams. (1) The stops side: `loadStops`, `applyOverrides`, `applied`, `splitTwoLanguageNames`, `buildStations`, `mergeStops`, `mergeSameNameStops`, `canonicaliseStopId`, the `ARRIVAL_DEPARTURE_PATTERNS` and the `GtfsStop` record. (2) The trips side: `loadStopTimes`, `addTrips`, `timeOrNone`, `withUntimedStopsFilled`, `hasPlaceholderTimes`, `hopMeters`, `cutAtNotRailStops`, both `shifted` methods, `addTrip`, `addOnReferenceClock`, `partServiceId`, `coachRule`, the `GtfsStopTime` record and `EdgeCounts`. (3) The orchestration that stays: `loadDirectory`, `parseAll`, `parseFeed`, `readFeed`, the rule-file collaborators, `reportUnusedOverrides` and the small helpers. The split is safe because the store must stay byte-identical, which `SearchSnapshotTest`, `BinaryCacheStoreTest` and the engine check prove without `-Dsnapshot.update`. `docs/ARCHITECTURE.md` names the loader's steps in the Source files table and the Data pipeline section: update both. Card `task_e6e8b4aa` ("Split GtfsFeedLoader along its seams") carries this as its brief.

The two search classes are lower priority: they sit under the oracle, but a split there needs `scripts/bench.sh` before and after to show no loss, and the `perf` rules of 2026-11-25 apply.

### 4b. The `service` package is flat (candidate 6)

134 of the 184 main classes share `com.railradius.service`, covering at least nine concerns:

- GTFS loading and merging: `GtfsFeedLoader`, `GtfsCsvReader`, `RailTripReader`, `ServiceCalendarReader`, `ParsedFeed`, `RailNetwork`, `StationDeduplicator`, `StationNameMatcher`, `StationNameVariants`, `StationNameCasing`, `SharedTrainMatcher`, `ForeignStopSnapper`, `StationCodes`, `StationOverrides`, `NotRailRules`, `RouteTypes`, `PlaceholderTrips`, `TrainCategories`, `TwoLanguageNames`, `StopNameTranslations`, `TripFrequencies`, `UntimedStops`, `TripRowBatcher`, `RareTrainFilter`, `FeedClock`, `RollingCalendar`, `StationSanity`, `CountryLocator`, `HomeCountries`, `NetworkRegions`, `MergedTrips`, `TimetableStoreBuilder`, `PastDays`, `DataQuality`, `FeedQualities`, `GtfsLoadProgress`, `GtfsLoadRunning`, `GtfsDataService`
- The store and the served graph: `TimetableStore`, `ServedGraph`, `TransitGraph`, `BinaryCacheStore`, `BinaryBlocks`, `VarInts`, `IntList`, `IntArrayKey`, `PackedMinutes`, `PackedStrings`, `StationTable`, `TripInfo`, `TripInfos`, `DayPatterns`, `ServiceDays`, `StoreNetworks`, `StoreRegion`, `ServedSummaries`, `StationSearchIndex`, `StationLabels`
- The search engine: `CompactReachabilitySearch`, `CompactTransferRound`, `CompactResult`, `RoundRides`, `RoundRiding`, `LabelArena`, `LabelDays`, `SearchScratch`, `ScratchCapacity`, `TripProgressFlat`, `StationCandidatesFlat`, `TransferWindowInts`, `DayQueues`, `ProductiveLimits`, `RegularJourneyChooser`, `ChosenPaths`, `HorizonDays`, `WeekPeriodDays`, `SearchHorizon`, `TripDays`, `NetworkMode`, `NetworkReachSearch`, `StopPatterns`, `SearchCounters`, `Parallel`, `SearchSnapshot`
- Admission and caching: `SearchAdmission`, `SearchGate`, `SearchRateLimiter`, `SearchRefusal`, `SearchRequestValidator`, `SearchOptions`, `InFlightSearches`, `ReachabilityCache`, `ReachabilityWarmer`, `ReachabilityService`, `ShownStations`
- Journeys and tracks: `JourneyLegBuilder`, `JourneyRunningDays`, `LocalTimes`, `RideListJourneys`, `TrackLines`, `TrackRoutes`, `TrackNetwork`
- Browser data: `BrowserDataFile`, `BrowserDataManifest`, `BrowserDataStore`, `BrowserTripTimes`
- Feed update centre and alerts: `FeedDownloader`, `FeedRegistry`, `FeedUpdateCenter`, `FeedValidity`, `FeedTrust`, `FeedBundle`, `FeedAlerts`, `FeedTimespan`, `EarlyEndingOperators`
- Station names: `StationNameData`, `StationNameLocalizer`, `Romanization`
- Offline build tools and their readers: `OsmPbfReader`, `ProtobufCursor`, `TrackNetworkExtract`, `UntimedLinesExtract`, `StationNameSources`, `WikidataSitelinks`, `WikipediaTitles`
- Runtime files and counters: `PmTiles`, `RailTileStore`, `BuildInfo`, `JsonFiles`, `UsageCounts`, `StartCounts`, `CoverageService`, `PointGrid`, among others

The Source files table in `docs/ARCHITECTURE.md` is the only map. Sub-packages would make the code navigable, but the classes lean on package-private access to keep APIs narrow (`TransitGraph.served()` and `serve()`, `GtfsFeedLoader`'s constructor, for example), and a split turns many of those public. Do it one concern at a time, starting where the coupling is least (station names, browser data, feeds), never in one sweep. Keep `browser-engine/pom.xml` in step: it copies `com/railradius/**` from the backend's classes and replaces `BinaryBlocks`, `Parallel` and `SearchRefusal` with stand-ins in `com.railradius.service`, and a stand-in must keep the package of the class it replaces.

### 4c. The server jar ships build tooling (candidate 5)

`main` methods in the backend besides the application: `SearchSnapshot` (the test oracle; it uses the package-private `TransitGraph.withToday`, so it stays), `StationNameSources`, `TrackNetworkExtract`, `UntimedLinesExtract`. With `OsmPbfReader`, `ProtobufCursor`, `WikidataSitelinks` and `WikipediaTitles` they are the offline tools that `scripts/rail-tracks.sh`, `scripts/rail-tiles.sh` and `scripts/station-names.sh` run from the packaged jar (`-Dloader.main=…` or `spring-boot:run -Dspring-boot.run.main-class=…`). A `tools/` Maven module next to `browser-engine/`, depending on the backend's classes, would keep the server jar lean and the boundary explicit; the three scripts and the Running section of `docs/ARCHITECTURE.md` change with it. `PmTiles`, `RailTileStore` and `BuildInfo` are runtime and stay.

### 4d. Configuration (candidate 7)

33 `@Value("${railradius.…}")` fields across the services, each with its own default; the keys are documented twice, in the `application.yml` comments and in the Configuration section of `docs/ARCHITECTURE.md`. One `@ConfigurationProperties` record per prefix (`railradius.search`, `.cache`, `.feeds`, `.gtfs`, `.usage`, …) would give the keys one typed home and fail at startup on a bad value (the rate-limit capacity check at startup exists in code already). Guidelines §4 prescribe `@Value` with a default, so this starts with a guideline change and a `decisions.md` line.

## 5. Frontend loading and caching (candidate 8)

- `index.html` loads `js/main.js` as one module; the browser then discovers imports wave by wave: 27 modules after `main.js`, then 14, then 1. There is no `modulepreload` hint. The second wave: `config.js`, `engine-rules.js`, `feed-alerts.js`, `feeds.js`, `i18n/de.js`, `i18n/en.js`, `journey.js`, `map-labels.js`, `query.js`, `rail-tiles.js`, `result-list-rules.js`, `running-days.js`, `station-sanity.js`, `theme-rules.js`; the third: `station-sanity-rules.js` (`engine-worker.js` is loaded by the Worker). `<link rel="modulepreload">` for these 15 lets the browser fetch everything in one wave. The admin-panel modules (`feeds.js`, `feed-alerts.js`, `station-sanity.js`, `station-sanity-rules.js`) load for every visitor although only the dev login shows the panel; a dynamic `import()` on login would spare them, if that fits the plain-modules style.
- `spring.web.resources.cache.cachecontrol.no-cache: true` applies to every static file, the 1.4 MB `frontend/vendor/` included, so each visit revalidates roughly 45 files (304s, cheap per file over HTTP/2 through Caddy, but a round trip each). A versioned vendor path (`vendor/maplibre-gl-6.22.0/`) served with a long `max-age` and `immutable` from a resource handler for `/vendor/**` in `WebConfig` keeps edits elsewhere visible on reload and the big files cached. Spring's resource chain can version CSS links but not ES module import specifiers, so JS versioning stays manual. Measure first: the network panel of a warm visit.

## 6. Operations and observability (candidates 9 and 10)

**Metrics.** Observability today is the `Search stats` INFO lines, `/api/admin/cache-stats`, `/usage` and `/start-counts`. Actuator is a dependency already, its exposure is `include: health` only, and `deploy/Caddyfile` answers 404 for `/actuator/*` except `/actuator/health`, so a `metrics` or `prometheus` endpoint would be reachable only through the admin's SSH tunnel, like `/api/admin`. Candidates: a timer around `SearchAdmission.admit` by transfer count and mode, gauges for the `SearchGate` permits and queue, Caffeine `recordStats()` on `ReachabilityCache`, warmer runs, refusals by reason, feed download results, JVM memory. Aggregate only, no per-client data, so the privacy policy is unaffected; `micrometer-registry-prometheus` would be a new dependency (ask first).

**Data refresh as one command.** Today: `scripts/api.sh feeds-download-outdated`, `scripts/api.sh reload-gtfs` on the dev machine (the full store needs about 3 GB of heap; the server runs with 2 GB and never builds it, decision of 2026-10-08), a `SearchSnapshot` same-result dump compared with the previous one (`docs/ARCHITECTURE.md` → Search oracle), then `scripts/deploy.sh status` and `scripts/deploy.sh data`. One `scripts/refresh-data.sh` in the style of `deploy.sh` could chain them and stop on a snapshot difference above a threshold. A cron on the server would reverse the decision of 2026-10-05 (the update centre never reloads by itself) and is not what this proposes.

No finding on the deploy and rollback path, the crash mail or the security filters.

## 7. Documentation (candidate 11)

- `docs/ARCHITECTURE.md` is 482 lines and 185 KB: each paragraph is one line, several run over 2,000 characters, and the Source files table has about 150 rows. Its header still says "Last reviewed: 2026-10-03" while the file changes almost daily. A split into `docs/architecture/` (index, running, data pipeline, store, search, API, frontend, configuration) under the same "same commit" rule would make reviews and agent loads cheaper; `CLAUDE.md`, `docs/CODING_GUIDELINES.md` §10.6 and `docs/agents/*.md` name the file and move with it. Bump the reviewed date after a full check.
- Guidelines §1 list Spring Boot as "webmvc, actuator", while `backend/pom.xml` also has `spring-boot-starter-mail` (feed alerts, F29). One line.
- `Map<String, Object>` responses remain on `/api/stats`, `/api/health` and several admin endpoints; §5 allows the existing ones, so no action, but new endpoints keep returning DTOs.

## Already decided or in the backlog (do not propose again)

- Port the search to Rust: issue #273; the research of 2026-12-13 recommends it for the browser engine only.
- Precomputed results for popular starts: issue #13; the research priced it (about 67 min on 12 threads for Europe's starts, 2.2 GB gzipped, valid for a day).
- A time-free search as a first paint: decided against on 2026-12-14; the network reach is a mode of its own (#281).
- The day horizon: done, 4 weeks by default with the whole timetable as an option (#274, 2026-12-17).
- Automatic feed reloads: decided against (2026-10-05, B24); the server cannot build the store at its heap size anyway.
- Dependabot version updates for Maven: off (2026-11-24, 2026-11-29).
- Spring Security or OIDC for the admin API: decided against (F6). An i18n library, an icon library, Turf and map tiles that need a key: all decided against.
- Virtual threads and `synchronized`: 14 blocks in six classes; no pinning problem on JDK 25 (JEP 491 landed in JDK 24). Not a finding.
- Security headers: `script-src 'self'` for the page, `'unsafe-eval' 'wasm-unsafe-eval'` only for the engine worker; cross-site and host checks in place. No security finding in this review, and by rule none would be written into a public file (`SECURITY.md`).

## Open issues on 2026-12-18

#297 rail lines without a timetable in the network reach (feature), #296 not-rail-stops imports a helper that isn't in git (bug), #289 world data feeds blocked or waiting (feature, needs decision), #273 Rust port (structure), #246 and #245 world data phases 3 and 2 (feature), #13 precompute popular starts (feature, needs full data), #6 licence audit of the feeds (structure).

## Proposed task cards

Proposed from the review session on 2026-12-18, expiring after a week unless started: `task_f218d688` "Run the shell suites and guideline checks in CI" (section 2) and `task_e6e8b4aa` "Split GtfsFeedLoader along its seams" (section 4a). Their briefs are those sections.

## How the numbers were taken

From the repo root in Git Bash:

```bash
git rev-parse --short HEAD                                            # e79fd14
find backend/src/main/java -name '*.java' -exec wc -l {} + | sort -rn | head -40
find backend/src/main/java -name '*.java' -exec wc -l {} + | awk '$1>400 && $2!="total"'
for p in config controller dto model service util; do printf '%s\t' "$p"; find backend/src/main/java/com/railradius/$p -name '*.java' | wc -l; done
grep -rh '@Test\|@ParameterizedTest' backend/src/test/java | wc -l   # 577
grep -rh '^test(' frontend/test/*.test.js | wc -l                     # 118
wc -l frontend/js/*.js frontend/css/*.css frontend/index.html | sort -rn | head -25
grep -rhn '@Value("\${' backend/src/main/java | wc -l                 # 33
grep -rn 'synchronized' backend/src/main/java | wc -l                 # 14
wc -c docs/ARCHITECTURE.md                                            # 185501
curl -s https://repo1.maven.org/maven2/org/springframework/boot/spring-boot-starter-parent/maven-metadata.xml | grep -o '<latest>[^<]*'
curl -s https://repo1.maven.org/maven2/org/teavm/teavm-core/maven-metadata.xml | grep -o '<latest>[^<]*'
curl -s https://registry.npmjs.org/maplibre-gl/latest | head -c 200
curl -s https://endoflife.date/api/spring-boot.json
curl -s "https://api.github.com/repos/FabianRath/RailRadius/issues?state=open&per_page=100"
```

The module waves come from a Node one-liner over `frontend/js/*.js` that follows every `from './x.js'` import from `main.js` breadth first and counts the modules per level. search.maven.org's search API is stale by over a year; use the `maven-metadata.xml` files on repo1 instead.
