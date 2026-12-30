# Drafts: landscape and graph as pages of their own

Drafts for the owner's approval, 2026-12-31. Nothing is on GitHub yet. P is the parent issue, 1 to 7 are its sub-issues; `[1]` to `[7]` point to these drafts and become issue numbers when they are opened. `#` marks an issue that exists.

Order: **1 → 2**, **3** beside them, then **4** makes the pages visible, then **6**. **5** can go at any time. **7** is optional.

---

## P. Landscape and graph as pages of their own

Label: `feature`

The landscape (#349) and the network graph (#325) are only in the admin panel, and each computes its picture in the browser again on every load. They become two pages of the site beside the search, one click apart and open at once.

### Decided
- Three addresses, `/` (search), `/landscape` and `/graph`, in one loaded page, so a switch is instant and a search isn't lost.
- A strip on top with the logo and three tabs: Search, Landscape, Graph (German: Suche, Landschaft, Graph). Chosen from five prototypes.
- A switch slides the pages sideways, in the order of the tabs. A visitor's station comes along to the other pages.
- The landscape covers Europe, as today. The graph covers every station we have.

### Prototype
Branch `prototype/pages`, variant A (`/?variant=A`); `frontend/prototype/README.md` says how to start it. It is a reference, not for merging: no tests of its own in the unit suite, texts outside the catalogues, seven countries.

### Order
1. [1] builds the terrain ahead on the server, [2] is the landscape page, [3] the graph page. Neither page is linked from anywhere yet.
2. [4] adds the tabs and with them makes both pages public.
3. [6] removes the old views from the admin panel.
4. [5] (phones) is independent. [7] (the whole network at once) is optional.

**Merged into `dev` only after release B is live (#394):** each of these would otherwise ship with it.

### Done when
- [1] to [6] are closed, and a visitor can open all three pages on a phone and on a computer.
- On the live server the landscape shows its first view within 3 s on a computer, and the graph within 1 s.

---

## 1. Build the landscape's terrain ahead on the server

Label: `feature` · Part of P

Today the first admin who opens the landscape waits about 10 s for the server to route the connections along the tracks, then every page load downloads about 17 MB and computes the terrain for 6 to 7 s. For visitors the finished terrain has to lie ready.

### Wanted
- After each load of the timetables the server builds the terrain once, in the background, and writes it as gzipped files named by their content, as `BrowserDataStore` does for the browser's timetable. They are published only while the graph they were built from is served.
- **Java, not Node:** the live server has no Node. `heightField`, `flattenWater`, `withAloneKm` and `thinned` of `frontend/js/landscape-field.js` move to Java, beside `AdminLandscapeView`, `DailyTrains` and `TrackTraffic`, which already make the counts and the tracks.
- **Two sizes of the heights**, so the page can show the coarse one first:

  | File | Cells | Size (gzipped) |
  |---|---|---|
  | First view | 3.7 km | about 0.5 MB |
  | Full detail | 0.9 km | up to 4.7 MB |
  | Stations and tracks | | about 2 MB |

  The sizes are estimates: the first two from seven countries' real stations copied over Europe, the last from the share of stations. Measure them on the full data.
- **The water from a file of its own.** Today the browser reads the coast from 110 map tiles of OpenFreeMap (10 MB, #371). The server should not depend on another host for its build: a script makes the mask once on the dev machine, with `water-tiles.js`, for a fixed grid over the landscape's box, and it is deployed like the rail tiles.
- Painting stays in the browser: it takes about 0.6 s for Europe in a worker.

### New public API (needs the owner's OK)
- `GET /api/landscape`: the version, path and size of each file; 404 while they are built or without timetables.
- `GET /api/landscape/{version}/…`: a file, cached for a year, as `/api/browser-data/{version}` is.

### To measure
- Heap and time of the build at `-Xmx2g`: one grid of Europe's size is about 50 MB.
- Search times while it builds, right after a start on the server's 4 shared cores.

### Done when
- The files are built after each load and served; on the full data their sizes, build time and memory are in `docs/HOSTING.md`.
- A test on `gtfs-mini` holds the Java terrain to `landscape-field.js` as long as both exist.
- Without the water file the terrain is built with slopes on the water and a warning, not left out.
- `api.md`, `configuration.md`, `data-pipeline.md` and `decisions.md` say so.

---

## 2. Landscape page at /landscape

Label: `feature` · Part of P · Blocked by [1]

### Wanted
- `/landscape` serves the page and opens the landscape. Not linked yet, and not in the sitemap: [4] does that.
- **A bar like the search's:** find a station, mountain height, number of stations, "Whole map". The scale of trains per day lies on the map.
- **Opens at once:** the coarse terrain first, then the full one in its place. The prototype showed a still picture meanwhile, which never fits the window; the coarse terrain replaces it.
- A station found is flown to and named with its trains per day. `?from=<station>` opens the page at that station, so a view can be shared.
- Works by touch: drag, pinch, tilt with two fingers, a tap names a station.
- Texts in both languages (`js/i18n/`), station names as on the search map.
- Without WebGL or without the files the page says so, as the search does without a map (#420).

### Say on the page
- It covers Europe, and shows trains of current timetables only: a country whose timetable has run out is flat (#349).
- Some counts are known to be off: Paris is too low without its suburban trains (depends on the Paris feed, #394), and some trains across a border count twice.

### Personal data
No new host: the water, borders and label fonts come from OpenFreeMap, as on the search map. The server counts loads of the map page (`PageViewFilter`). If loads of `/landscape` and `/graph` count too, "the map page" in `legal.html` and `legal-de.html` has to say so. **Tell the owner before this ships.**

### Where
`network-landscape.js` and `map-landscape.js` hold today's view, `landscape-style.js` its style. In the prototype: `landscape-view.js`, `terrain-worker.js`.

### Done when
- On the full data the first view stands within 3 s on the dev machine with an empty cache, and the full detail follows without a jump.
- Tried on a real phone.
- The browser smoke test opens it on the `mini` profile.

---

## 3. Graph page at /graph

Label: `feature` · Part of P

### Wanted
- `/graph` serves the page and opens the graph. Not linked yet.
- **Opens on one station and its surroundings**, 3 links away: the station in `?from=`, else the example station of the visitor's country, as the search does. Laying that out takes 3 to 130 ms in the browser, and up to 0.4 s for 5 links (measured in Node on seven countries), so nothing has to be prepared on the server.
- **Not the whole network at first:** it is a dense ball that says little, and laying it out takes about 30 s for all stations. See [7].
- A bar like the search's: find a station, links away, number of stations shown. A click or tap on a station moves to its surroundings.
- **Coloured by country**, not by timetable feed as in the admin panel, with the countries' names in the visitor's language.
- **Pinch zoom.** The admin graph has only the mouse wheel; the prototype's pinch is untested.
- Without a mouse there is no hovering: a station's name and links need another way to show.
- A limit for the links away, so that a layout stays short on a phone. The admin panel allows 1,000.

### New public API (needs the owner's OK)
`GET /api/graph`: the stations (ID, name, country) and the links between them, versioned and cached like [1]'s files. About 0.7 MB gzipped for all stations (estimated from 0.17 MB for 11,876). `AdminNetworkGraphView` builds the same answer today.

### Where
`network-graph.js` (tied to the admin panel's elements), `network-graph-canvas.js`, `network-graph-rules.js`, `network-embedding.js`, `network-layout.js`. In the prototype: `graph-view.js`.

### Done when
- On the full data the page shows a station's surroundings within 1 s on the dev machine with an empty cache.
- Tried on a real phone, including the pinch.
- The browser smoke test opens it on the `mini` profile and moves to another station.

---

## 4. Tabs for the three pages, with a slide between them

Label: `feature` · Part of P · Blocked by [2] and [3]

This makes the landscape and the graph public.

### Wanted
- **A strip on top:** the logo, the three tabs, and at the right the language, theme and info buttons. On phones those three buttons stay on the map. The tabs are real links, so they open in a new tab and can be shared.
- The search bar loses its logo cell (210 px). Check whether it now fits in one row below 1280 px.
- **The slide:** 0.4 s, in the order of the tabs, the line under the tab glides along. None for visitors who switched animations off, a plain change where the browser can't do it.
- **Back and forward** go through the pages.
- **The station comes along:** one the visitor searched, typed or picked. The landscape shows its overview first and then flies there, the graph opens on it, and one picked there is filled in on the search, ready for "Go". The page's own example station doesn't count. Coming back leaves a view as it was.
- **Loading ahead:** on a computer, once the search map is idle, the other pages' data and the coarse terrain. On a phone, or with data saving on, only when a page is opened.
- Titles, `aria-current`, and nothing of a hidden page reachable by keyboard. `/landscape` and `/graph` go into the sitemap.

### Learned in the prototype
- During a view transition the browser covers everything that has a transition name with a picture, and what is under it takes no clicks. By default that is the whole page. So only the page's part gets a name, `:root` gets `none`, and `::view-transition` lets clicks through.
- A second click must not cut the slide off, or the pages jump: it speeds the running one up, and the next starts about 0.1 s later.
- Playwright's `click()` waits until an animation is over, so it hides exactly this fault. Test with raw `page.mouse.click()` and `page.touchscreen.tap()`, as `e2e/prototype-quick.mjs` does.

### Done when
- Clicks 30, 90, 180 and 300 ms after the last one end on the page clicked last, with mouse and touch, in Chromium and WebKit; checked by hand in Firefox.
- The page's first load of the search is no slower than before: measure it.
- Tried on a real phone, in both languages.
- The frontend docs and `decisions.md` say why this navigation was chosen and the others weren't.

---

## 5. On phones the search form folds into one line after a search

Label: `feature` · Part of P and of #404

The first step of #404 (its question 1). On a phone the form takes about 45 % of the screen even after the search. In the prototype it folds into one line ("Vienna Hauptbahnhof · 1 change", and the number of stations) that opens on a tap.

### Wanted
- Folds once a search has reached stations, below 768 px. The computer's layout stays.
- The line names the search that ran: station, changes, and the journey limit if one is set. The number of stations still opens the list.
- A tap opens the form. It also opens by itself when another page hands it a new station ([4]).
- The map fits the results to the room it has after the folding.
- Long names and German texts at 360 px.

### Not part of it
The other questions of #404: the journey sheet, the round buttons, landscape format.

### Done when
- After a search on a 384 × 660 phone the map has at least 80 % of the screen, with the tabs of [4] in place (prototype: 82 %, and 52 % with the form open).
- Tried on a real phone; the decision is noted in #404.

---

## 6. Remove the Network tab from the admin panel

Label: `structure` · Part of P · Blocked by [4]

With both views public, the admin panel's Network tab shows the same twice, from code that builds the terrain in the browser.

### Remove
- The tab in `index.html` and `admin-panel.js`, `network-landscape.js`, the building half of `landscape-worker.js` and `landscape-field.js`, and what only the tab uses of `network-graph.js` and `network-graph-html.js`.
- `/api/admin/debug/network` and `/api/admin/debug/landscape` with their DTOs, if nothing else asks for them.
- `water-tiles.js` moves to the script of [1].
- Tests, styles and docs of all of these, among them the Network part of `e2e/admin.spec.js`.

### Lost with it
The graph coloured by timetable feed and the whole network at once. If the owner still wants the feed colours for checking data, keep them as a switch the page shows only after the dev login.

### Done when
- `modules.test.js` and the other frontend tests pass without the removed modules, and #349 is closed.

---

## 7. Show the whole network at once in the graph

Labels: `feature`, `needs decision` · Part of P · optional

The public graph opens on one station ([3]). The whole network was in the prototype behind a button, finished in 0.2 s because its layout was made ahead.

### Why it is open
- It is mostly a dense ball: pretty from afar, but nobody can read a line in it.
- Its layout takes about 30 s for all stations, so it has to be made ahead, on a server without Node.

### Ways
| | Work | Drawback |
|---|---|---|
| Leave it out | none | the picture is gone |
| Compute it in the visitor's browser when asked | small | about 30 s of waiting, longer on a phone |
| Port the layout to Java | about 440 lines of JS with their tests | the same rules twice, in Java and in the page |
| Port it to the Rust engine, for the server and the page | the most | a second WebAssembly file, but one set of rules |

### Done when
- The owner has seen the public graph for a while and decided.
