# Directory layout

_Part of the architecture docs ([index](../ARCHITECTURE.md)). Last reviewed: 2026-12-18._
_Describes the code as it is now. Update it in the same commit as any change it covers (see CLAUDE.md → Workflow). After a full check of this file against the code, bump its date._

```
RailRadius/
├── README.md, LICENSE (AGPL-3.0), SECURITY.md, CLAUDE.md, docs/ (ARCHITECTURE and architecture/ by topic, CODING_GUIDELINES, decisions, HOSTING, gtfs-sources, bench-stations.txt, internals.html: diagrams of the search, the browser data and the store, open in a browser, reports/: dated reviews of the codebase, research/: one-off experiments with their reports, not built or shipped: search-2026-12/ (REPORT.md: language, day horizon and algorithm tests of the search), notes/: GITIGNORED personal notes), scripts/ (api.sh, engine.sh, bench.sh with bench-browser.mjs and perf-check.sh, probe.sh, mini-data.sh, borders.sh with borders.mjs, map-files.sh, rail-tiles.sh with rail-tiles.yml and untimed-tiles.yml, rail-extract.sh (runs `OsmExtractFilter`) with its test in test/, rail-tracks.sh with track-regions.txt, station-names.sh, lib/backend-jar.sh and lib/work-lock.sh (their tests in test/), lib/http.mjs (the Overpass and form POST with retries that the data scripts share, #296; its test in test/), convert-timetable/ (convert.mjs and its modules, station-matches.txt, running-days.txt; its test in test/), known-trains.sh, data-refresh.sh with server-refresh.sh, crash-mail.sh, send-mail.sh, provision.sh, deploy.sh and deploy-swap.sh with their tests in test/, check-guidelines.sh)
├── deploy/                           # what scripts/provision.sh installs on the server (#157): railradius.service, Caddyfile,
│                                     #   railradius.env.example, journald.conf, sshd.conf, and the weekly data refresh:
│                                     #   railradius-refresh.service, .timer and .env (HOSTING.md)
├── frontend/                         # the page: markup, styles, modules, vendored and built assets (architecture/frontend.md)
├── e2e/                              # the Playwright smoke test of the page on the mini profile (#308): package.json,
│                                     #   playwright.config.js (starts the backend), smoke.spec.js; dev only
├── engine/                           # the search in Rust (#273), built to WebAssembly for the browser: src/, js/ (the loader
│                                     #   engine.js with its helper threads, and the build check check.mjs, #10), see ARCHITECTURE.md → Tech stack
└── backend/
    ├── pom.xml
    ├── src/main/java/com/railradius/{controller,service,dto,model,config}/
    ├── src/main/resources/application.yml (+ application-dev.yml, application-mini.yml), borders/countries.geojson (country borders),
    │                                          #   station-aliases.txt, station-codes.txt, station-overrides.txt, not-rail.txt, feed-quality.txt, train-number-feeds.txt, operator-short-names.txt, route-types.txt, two-language-names.txt, placeholder-trips.txt, train-categories.txt, train-name-rules.txt, station-name-rules.txt, train-category-columns.txt,
    │                                          #   feed-roots.pem (extra TLS roots)
    ├── config/application.yml                 # GITIGNORED local secrets (feed credentials), optional
    ├── config/gtfs-feeds.txt                  # GITIGNORED download URLs per feed, for the update center
    ├── src/test/java/com/railradius/           # service/ (GtfsDataService, Reachability*, GtfsTestFixtures), util/, config/ tests
    ├── src/test/resources/junit-platform.properties # test classes run side by side
    ├── src/test/resources/gtfs-mini/          # hand-written fixture feeds (see its README)
    ├── src/test/resources/search-snapshots/   # search oracle recordings of gtfs-mini, one per feed combination (strict; same-result/ for same result; theoretical/ for the theoretical mode, #280)
    └── data/                                  # GITIGNORED
        ├── gtfs/            # gtfs_<country>.zip, previous/ (zips replaced by the update center), broken/, list.txt (old download list), maps
        ├── gtfs-dev/        # 3 small feeds for the dev profile
        ├── gtfs-mini/       # gtfs-mini test feeds zipped by scripts/mini-data.sh for the mini profile (#21)
        ├── snapshots/       # search oracle dumps of dev and full data
        ├── gtfs-store.bin   # what the app serves, as primitive arrays (generated, S20)
        ├── *.build.json     # next to gtfs-store.bin, rail-tracks.bin, rail-tiles.pmtiles, untimed-lines.json and station-names.json: when and from which inputs each was built (BuildInfo, #156)
        ├── gtfs-store-sanity.json # the station sanity report of the last load from the zips (generated, #115)
        ├── browser-data/    # the gzipped timetable for browsers, newest version only (generated, #9)
        ├── osm-rail/        # Geofabrik extracts and the planet (#104), their rail-only copies (*.rail.osm.pbf, #140; the dev area's merged into dev.rail.osm.pbf, #173), their names copies (*.names.osm.pbf, #205), each copy's record (*.filter), what the tile build keeps next to an extract (its train routes, *.routes; its two layers, *.pmtiles; its rail lines without timetable, *.untimed-lines.geojson, #247; their stamps, *.stamp) and the pinned Planetiler jar for scripts/rail-tiles.sh (downloaded, #93)
        ├── *.stamp, *.lock  # next to the built files: what each was built from, and the lock held while it is built (#416)
        ├── rail-tiles.pmtiles # the rail-only basemap tiles, one PMTiles v3 file with gzipped tiles (built by scripts/rail-tiles.sh, #93, #173)
        ├── rail-tracks.bin  # the track network journeys are routed on (built by scripts/rail-tracks.sh, #110)
        ├── not-rail-stops/  # per country, the OSM routes, stations and tracks scripts/not-rail-stops/generate.mjs makes a feed's not-rail stop and edge rules from, and each feed's stop classes for review (#244)
        ├── converted/       # per converted source (#245): its downloaded timetable (source/) and the Overpass answer for its stations (osm-stations.json), read by scripts/convert-timetable/convert.mjs
        ├── station-names/   # wikipedia-titles.json, the Wikipedia titles of places by Wikidata ID, kept across builds (scripts/station-names.sh, #205)
        ├── untimed-lines.json # the rail lines without timetable the network reach rides (written by scripts/rail-tiles.sh, #297)
        └── station-names.json # what station names in the interface languages are made from (built by scripts/station-names.sh, #205)
```
