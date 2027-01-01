# Directory layout

_Part of the architecture docs ([index](../ARCHITECTURE.md)). Last reviewed: 2026-12-18._
_Describes the code as it is now. Update it in the same commit as any change it covers (see CLAUDE.md → Workflow). After a full check of this file against the code, bump its date._

```
RailRadius/
├── README.md, LICENSE (AGPL-3.0), SECURITY.md, CLAUDE.md, GLOSSARY.md, start.bat
├── .claude/, .github/                # skills and hooks; CI and Dependabot
├── docs/                             # ARCHITECTURE and architecture/ by topic, CODING_GUIDELINES, decisions, HOSTING, the
│                                     #   feed surveys (gtfs-sources*.md, timetable-sources-world.md), agents/, research/ (reports of one-off experiments),
│                                     #   internals.html (diagrams, open in a browser), reports/ (dated reviews), test facts
│                                     #   and bench sets (*.txt); notes/ is GITIGNORED
├── scripts/                          # dev, data build and server scripts, what each does is in its header; lib/ (shared
│                                     #   by them), convert-timetable/, not-rail-stops/, test/
├── deploy/                           # what scripts/provision.sh installs on the server (#157): railradius.service, Caddyfile,
│                                     #   railradius.env.example, journald.conf, sshd.conf, and the weekly data refresh:
│                                     #   railradius-refresh.service, .timer and .env (HOSTING.md)
├── frontend/                         # the page: markup, styles, modules, vendored and built assets (architecture/frontend.md)
├── e2e/                              # the Playwright smoke test of the page on the mini profile (#308): package.json,
│                                     #   playwright.config.js (starts the backend), smoke.spec.js (searches, journeys), controls.spec.js (map, form,
│                                     #   list), admin.spec.js (dev login, admin tabs), helpers.js; dev only
├── engine/                           # the search in Rust (#273), built to WebAssembly for the browser: src/, js/ (the loader
│                                     #   engine.js with its helper threads, and the build check check.mjs, #10), see architecture/search.md → Engine modules
└── backend/
    ├── pom.xml
    ├── .mvn/                                  # jvm.config (options of Maven's own JVM), wrapper/ (the Maven version)
    ├── src/main/java/com/railradius/{controller,service,dto,model,config,util}/ # and RailRadiusBackendApplication.java
    ├── src/main/resources/                    # application.yml (+ application-dev.yml, application-mini.yml), borders/
    │                                          #   (country borders), the loader's rule files (*.txt), feed-roots.pem
    ├── config/application.yml                 # GITIGNORED local secrets (feed credentials), optional
    ├── config/gtfs-feeds.txt                  # GITIGNORED download URLs per feed, for the update center
    ├── src/test/java/com/railradius/           # controller/, service/, util/, config/ tests
    ├── src/test/resources/{application-test.yml,logback-test.xml,*.txt} # keep the tests off backend/data and quiet; the tests' rule files, which replace the app's
    ├── src/test/resources/junit-platform.properties # test classes run side by side
    ├── src/test/resources/gtfs-mini/          # hand-written fixture feeds (see its README)
    ├── src/test/resources/search-snapshots/   # search oracle recordings of gtfs-mini, one per feed combination (strict; same-result/ for same result; theoretical/ for the theoretical mode, #280; whole-timetable/ only where that differs from strict, #274)
    └── data/                                  # GITIGNORED
        ├── gtfs/            # gtfs_<country>.zip, previous/ (zips replaced by the update center), broken/, parsed/ (parsed feeds kept between loads, #417), list.txt (old download list), maps
        ├── gtfs-dev/        # 3 small feeds for the dev profile
        ├── gtfs-mini/       # gtfs-mini test feeds zipped by scripts/mini-data.sh for the mini profile (#21)
        ├── snapshots/       # search oracle dumps of dev and full data
        ├── refresh/         # the data refresh's folder (scripts/data-refresh.sh): zips, stores, state, report
        ├── usage-counts.json, start-counts.json # UsageCounts and StartCounts
        ├── gtfs-store.bin   # what the app serves, as primitive arrays (generated, S20)
        ├── moved-stations.tsv # old station IDs and the station each stands for now, from the data refresh (#424)
        ├── timetable-updates.zip # the timetable updates of the store, from the data refresh (#486)
        ├── *.build.json     # next to gtfs-store.bin, rail-tracks.bin, rail-tiles.pmtiles, untimed-lines.json and station-names.json: when and from which inputs each was built (BuildInfo, #156)
        ├── gtfs-store-sanity.json # the station sanity report of the last load from the zips (generated, #115)
        ├── gtfs-dev-store.bin, gtfs-mini-store.bin, browser-data-dev/, browser-data-mini/ # the same for the dev and mini profiles
        ├── feed-alerts*.json # the alert mail's on/off and pauses, one per profile (FeedAlerts)
        ├── perf-check/      # what scripts/perf-check.sh writes
        ├── browser-data/    # the gzipped timetable for browsers, newest version only (generated, #9)
        ├── map-names/       # station names by area, the current version and the one before (generated, #481); map-names-dev/ and map-names-mini/ for the other profiles
        ├── landscape/       # the landscape's terrain and stations, gzipped, newest only (generated, #464); landscape-dev/ and landscape-mini/ for the other profiles
        ├── water-mask.bin   # the sea and large lakes under the landscape (built by scripts/water-mask.mjs, #464)
        ├── graph-layout.tsv.gz # where the whole network's stations lie (built by scripts/graph-layout.mjs, #488); graph-layout-dev.tsv.gz and -mini for the other profiles
        ├── osm-rail/        # Geofabrik extracts and the planet (#104), their rail-only copies (*.rail.osm.pbf, #140; the dev area's merged into dev.rail.osm.pbf, #173), their names copies (*.names.osm.pbf, #205), each copy's record (*.filter), what the tile build keeps next to an extract (its train routes, *.routes; its two layers, *.pmtiles; its rail lines without timetable, *.untimed-lines.geojson, #247; their stamps, *.stamp) and the pinned Planetiler jar for scripts/rail-tiles.sh (downloaded, #93)
        ├── *.stamp, *.lock  # next to the built files: what each was built from, and the lock held while it is built (#416)
        ├── rail-tiles.pmtiles # the rail-only basemap tiles, one PMTiles v3 file with gzipped tiles (built by scripts/rail-tiles.sh, #93, #173)
        ├── base-tiles.pmtiles, base-tiles-small.pmtiles # the base map's tiles, PMTiles v3 with Brotli tiles: the world to zoom 14, and the one to zoom 5, whose copy in backend/src/main/resources/map/ is in git and in the jar (scripts/base-tiles.sh, #479, #482); work files and the log in osm-rail/base-tiles/; base-tiles.pmtiles.sha256 is scripts/deploy.sh's note of its checksum
        ├── rail-tracks.bin  # the track network journeys are routed on (built by scripts/rail-tracks.sh, #110)
        ├── not-rail-stops/  # per country, the OSM routes, stations and tracks scripts/not-rail-stops/generate.mjs makes a feed's not-rail stop and edge rules from, and each feed's stop classes for review (#244)
        ├── converted/       # per converted source (#245): its downloaded timetable (source/) and the Overpass answer for its stations (osm-stations.json), read by scripts/convert-timetable/convert.mjs
        ├── station-names/   # wikipedia-titles.json, the Wikipedia titles of places by Wikidata ID, kept across builds (scripts/station-names.sh, #205)
        ├── untimed-lines.json # the rail lines without timetable the network reach rides (written by scripts/rail-tiles.sh, #297)
        └── station-names.json # what station names in the interface languages are made from (built by scripts/station-names.sh, #205)
```
