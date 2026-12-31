# RailRadius

**Where can I get by train from here, with at most N changes?**

Pick a start station and a maximum number of transfers. RailRadius then shows every rail station you can reach, coloured by how many changes it takes. Click a station to see the journey leg by leg.

It covers rail in more than 50 countries: most of Europe, from Portugal to Finland and from Ireland to Turkey, with cross-border operators such as Eurostar and European Sleeper, and countries beyond it such as the United States, Japan and China. Stations that appear in several countries' feeds are merged, so a search can cross borders.

## How it works

1. **Load:** GTFS timetable feeds (one zip per country or operator) are parsed. Only rail routes are kept.
2. **Merge:** the feeds are combined into one network, and the same station from different feeds (e.g. a border station) is merged into one.
3. **Search:** a round-based search, written in Rust, from the start station finds every station reachable with 0, 1, … N transfers, with the fastest journey to each.
4. **Show:** a MapLibre map draws the results as they arrive, streamed from the server via Server-Sent Events. A desktop browser can also run the same search itself, compiled to WebAssembly.

The parsed network is stored in a compact binary file, so the full dataset starts in about 3 seconds.

More detail: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md). Design decisions and their reasons: [docs/decisions.md](docs/decisions.md).

## Tech stack

- **Backend:** Java 25, Spring Boot 4, Caffeine, hand-written GTFS parser. Tests use JUnit 5 and AssertJ.
- **Search engine:** Rust, standard library only, built to a native library for the server and to WebAssembly for the browser.
- **Frontend:** vanilla JavaScript (ES modules, no build step), [MapLibre GL JS](https://maplibre.org/) and map tiles of its own. The backend serves it.

## Running it locally

You need **JDK 25** and **Rust** ([rustup](https://rustup.rs/), then `rustup target add wasm32-wasip1-threads`). Maven comes with the repo as a wrapper (`mvnw` / `mvnw.cmd`).

Build the search engine first, in the repo root (Git Bash or any POSIX shell), and again after a change in `engine/`; without it the server does not start and the tests that search fail:

```bash
scripts/engine.sh build
```

The timetable data is not in the repo (the zips are several GB), and neither is the list of download links. A fresh checkout starts empty. To try the app at once on made-up test data, run `scripts/mini-data.sh` in the repo root, then `./mvnw spring-boot:run -Dspring-boot.run.profiles=mini` in `backend/`. For real feeds, first write your own `backend/config/gtfs-feeds.txt`, one `source;url` line per feed (see [configuration](docs/architecture/configuration.md)); [docs/gtfs-sources.md](docs/gtfs-sources.md) lists the publishers.

### One click on Windows

Double-click `start.bat` in the repo root. It builds the search engine (it needs Git for Windows and Rust, see above), starts the server with the full dataset and opens <http://localhost:8080/> in your browser when it is ready. For the small dev dataset run `start.bat dev`. Either way the admin token for **Dev login** is `dev`, unless `RAILRADIUS_ADMIN_TOKEN` is set. Close the window to stop the server.

### Small dev dataset (Austria, Hungary, Slovakia)

From `backend/`:

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

On Windows PowerShell use `.\mvnw.cmd` instead of `./mvnw`.

Then load the data:

1. Open <http://localhost:8080/>.
2. Click **Dev login** (bottom left of the map) and enter the token `dev`.
3. Open the **Admin panel** → **Feeds** → **Download outdated**.
4. Go to **Tools** → **Rebuild from zips**.

The same with the shell helper (Git Bash or any POSIX shell): `scripts/api.sh feeds-download-outdated`, then `scripts/api.sh reload-gtfs`.

Hungary's feed needs a free account from MÁV, so it is skipped without credentials. [docs/gtfs-sources.md](docs/gtfs-sources.md) explains how to set them.

### Full dataset

```bash
./mvnw package -DskipTests
java -Xmx3g -XX:+UseCompactObjectHeaders -jar target/railradius-backend-0.0.1-SNAPSHOT.jar
```

Building the network from the zips the first time works with that too; a reload beside the served data needs more, `-Xmx5g`, as `start.bat` sets. Serving it afterwards runs in much less: [docs/HOSTING.md](docs/HOSTING.md) has the memory measurements and a production setup.

### Tests

```bash
scripts/engine.sh build
mvn -f backend/pom.xml test
```

The tests run on `gtfs-mini`, a small hand-written set of feeds in `backend/src/test/resources/gtfs-mini/`.

## Data sources and licences

The timetables come from national rail operators, transport ministries and open-data volunteers. Every feed, its publisher and its licence is listed in [docs/gtfs-sources.md](docs/gtfs-sources.md) and credited in the app's **About → Sources** tab.

The feeds keep their own licences (mostly CC BY 4.0, CC0 or ODbL). The code licence below does not apply to them.

Map data © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors ([ODbL](https://opendatacommons.org/licenses/odbl/1-0/)). The base map's tiles are built with the rules of [OpenMapTiles](https://www.openmaptiles.org/) (schema CC BY 4.0, code BSD) by `scripts/base-tiles.sh`; the landscape view still loads tiles from [OpenFreeMap](https://openfreemap.org/). The repository holds a small one of the world to zoom 5, `backend/src/main/resources/map/base-tiles-small.pmtiles`, built from OpenStreetMap and [Natural Earth](https://www.naturalearthdata.com/) (public domain).

## Contributing

Bugs, ideas and planned work are tracked in [GitHub Issues](https://github.com/FabianRath/RailRadius/issues). Please report security problems privately, as described in [SECURITY.md](SECURITY.md).

Code conventions: [docs/CODING_GUIDELINES.md](docs/CODING_GUIDELINES.md).

## Licence

The RailRadius code is licensed under the [GNU Affero General Public License v3.0](LICENSE). If you run a modified version as a public service, you must publish your changes under the same licence.

Bundled third-party code keeps its own licence: MapLibre GL JS and the fonts in `frontend/vendor/` (Source Serif 4 and Noto Sans, both SIL OFL 1.1), and the Lucide icons in the header of `frontend/js/icons.js`.
