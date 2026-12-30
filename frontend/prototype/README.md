# Prototype: search, landscape and graph as three pages

Never merge. The question was how a visitor switches between the three pages; five answers run on the real page as
`?variant=A` to `E`. **A was chosen**: a strip with tabs on top, a sideways slide, and the visitor's station comes along.
B was too hidden, D looked like three styles of one map instead of three pages, E was fun but not practical, C put a
second bar under the phone's journey sheet. The plan for the real pages is in `issues.md`.

## Start it
1. Put the zips of a few neighbouring countries with current timetables into `backend/data/gtfs-proto/`. The screenshots
   used Austria, Czechia, Hungary, Poland, Slovakia, Slovenia and Switzerland.
2. Start the backend on them, from the repo root (one line):
   `mvn -q -f backend/pom.xml spring-boot:run -Dspring-boot.run.profiles=dev "-Dspring-boot.run.jvmArguments=-Xmx2g -XX:+UseCompactObjectHeaders -Dserver.port=8085 -Drailradius.gtfs.directory=./data/gtfs-proto -Drailradius.gtfs.store-file=data/gtfs-proto-store.bin"`
3. Build the finished landscape and graph: `node frontend/prototype/build.mjs landscape` and `node frontend/prototype/build.mjs graph`
4. Open `http://localhost:8085/?variant=A`

`e2e/prototype-*.mjs` take the pictures and test the switching (after `npm ci` in `e2e/`).
