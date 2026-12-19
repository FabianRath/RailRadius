# Where is the limit of the search? (2026-12-13)

A night of experiments on whether a different data structure, algorithm or language could make the search much faster or lighter before world data (2–3× Europe) arrives. Machine: the dev box (Ryzen 5 3600XT, 6 cores / 12 threads, 16 GB, Windows 10), nothing else running. Data: the full-data store of 2026-12-12 (`backend/data/perf5x/store.bin`, 37,307 stations, 359,140 search trips, 4.79 M stop events), today 2026-12-12, wait 0–180 min, 5 transfers.

**Short answer.** The search is not held back by Java or by a missing textbook algorithm. Three findings:

1. **Language: Rust is 1.65× faster than Java on identical code, and 1.35× faster than TeaVM in the browser.** Worth it for the browser engine; for the server, not on its own.
2. **Most of the cost is the days, not the times.** Merging the 63 week-period day bits into fewer makes the prototype up to 2.5× faster. Keeping exact days but over a shorter horizon (6 or 12 weeks instead of 54) gives the real engine 1.45× or 1.19× at a small, one-sided loss: trains that only run later than the horizon (0.29 % or 0.11 % of stations). This is the cheapest lever, and it is a product decision.
3. **Ignoring time and days altogether answers in 44 ms (30× faster), but shows 18–26 % false stations.** Too wrong for the map; usable as an instant first paint or as a bound.

Search cost does not grow with the world: a search stays inside its own connected network (`StoreNetworks`), so adding Japan left every European search at the same speed (±5 %, `docs/HOSTING.md` → Japan). The world grows memory, not search time, except in dense networks: per station reached, Japan costs ~3× Europe.

## Setup

- `harness/FlatExport.java` writes the server store's search data as flat little-endian arrays (`flat.bin`: trip → events, per event station, departure and arrival seconds, may-leave flag; per trip its `WeekPeriodDays` mask as of today) and `stations.txt`. 66 MB.
- `harness/RadOracle.java`: the server's search (`CompactReachabilitySearch`, `dev` with #267) on a list of starts, writing per station its paths (`transfers:minutes`). Oracles: the 20 `full` bench starts and 200 random stations (seed 7).
- `proto-rs/src/main.rs`: a prototype written from scratch, the same idea as the server's search in ~450 lines: all start departures at once, one round per transfer count, per stop event the shortest duration and the days already reached (a ride stops when it can't beat either), per station a sweep of departures against the arrivals within 0–180 min, the journey's days as a 63-bit `WeekPeriodDays` mask, past-midnight waits shifting the mask a day. It reports the fastest minutes per station and transfer count. It lacks productive limits, the regular-journey chooser (B26), twin days and the networks, and it is single-threaded.
- `proto-java/ProtoSearch.java`: the prototype line for line in Java; byte-identical output. `proto-teavm/`: that Java compiled by TeaVM 0.17 to WebAssembly GC, exactly as `browser-engine/` builds the site's engine. `proto-rs-wasm/`: the Rust compiled to `wasm32-unknown-unknown`. `bench-wasm.mjs` times both in Node 24.
- `harness/compare.py`: a result against the oracle: stations missing and extra, fewest transfers per station, minutes.

**The prototype is a fair stand-in.** Against the server on the 20 bench starts it misses 0.15 % of the stations, adds 0.02 %, and 99.7 % have the same fewest transfers (random starts: 0.26 % missing, 0.54 % extra). Its minutes differ more, mostly because it reports the fastest train while the server shows the regular one (B26). Single-threaded it takes 22.4 s for the 20 starts, the server's engine 19.7 s on one thread (`docs/HOSTING.md`, with its productive limits).

## 1. Language

Same algorithm, same results, 20 bench starts, sum of the best of 3 per start, one thread:

| Build | Sum | p50 / p95 | Memory |
|---|---|---|---|
| Rust, native | 22.0 s | 1,386 / 1,831 ms | |
| Rust → WebAssembly, in Node | 26.4 s | 1,653 / 2,196 ms | 744 MB RSS, 41 KB `.wasm` |
| TeaVM → WebAssembly GC, in Node (the site's toolchain) | 35.7 s | 2,245 / 2,949 ms | 952 MB RSS, 29 KB `.wasm` |
| Java (HotSpot, JDK 25) as first ported | 39.0 s | 2,395 / 3,281 ms | |
| Java, arrays hoisted into locals | 36.3 s | 2,257 / 3,032 ms | |

- Java's gap is in three tight loops of the transfer sweep (JFR: the window's dominance filter, the best-arrival pick, the ride's prune check). GC is under 1 %. C2 must reload arrays the loop might change through another `int[]`; LLVM knows from Rust's borrow rules that they can't, and vectorises and unrolls better. Hoisting by hand recovers 7 %; the remaining 1.65× is code generation.
- **In the browser TeaVM is as fast as HotSpot on this flat-array code**, and Rust → WebAssembly is 1.35× faster than TeaVM, 20 % less memory. The site's real engine fares worse under TeaVM (2.0× its JVM single-thread time, `HOSTING.md`), since it uses more objects and collections than this prototype; a Rust engine would not have that penalty.
- What a rewrite would cost: ~3,000 lines of the search, store, journeys and browser file in a second language, and the browser engine check (#10) against a Java server, or the server in Rust too. The server's numbers say it is not needed there: a search runs in parallel on 4 vCores, the heap is the limit, not the CPU.

### Re-run with the 4-week day format (2026-12-19, for #273)

After #274 the search's day masks are one bit per date of the 4 weeks from today (`HorizonDays`, 28 bits), and a wait past midnight is a plain shift. `FlatExport` now takes the horizon (`4w` writes header magic `FL28`, `all` the old `FLAT`, byte-identical to the export above), and the prototypes shift by the magic. The same store and day (2026-12-12), the 20 bench starts, best of 3, 5 transfers, one thread, the same machine, nothing else running:

| Build | Whole timetable (63 bits) | 4 weeks (28 bits) | Memory (4 weeks) |
|---|---|---|---|
| Rust, native (two runs) | 24.8 / 24.2 s | 22.4 / 22.9 s | |
| Rust → WebAssembly, in Node | 27.9 s (1,740 / 2,310 ms) | 26.9 s (1,593 / 2,215 ms) | 719 MB RSS |
| TeaVM → WebAssembly GC, in Node | 37.1 s (2,340 / 3,074 ms) | 35.3 s (2,132 / 2,931 ms) | 826 MB RSS |
| Java (HotSpot, JDK 25) | 38.0 s | 36.3 s | |

- **The language gap holds on the new format**: Rust native is 1.6× Java, Rust → WebAssembly 1.31× TeaVM with 13 % less memory (1.33× and 8 % on the whole timetable). The whole-timetable times are ~10 % slower than the table above for every build alike, run-to-run spread of the machine.
- The prototype gains only 1.05–1.1× from the shorter mask, less than the real engine (1.14–1.22×, `HOSTING.md` → Search horizon): its rides are already pruned per stop event, and this store holds few dates past the timetable change of 2026-12-13.
- Correctness: Java's output equals Rust's byte for byte on both formats. Against the server's 4-week search (`RadOracle`, `dev` at 23bbbe2) the 4-week prototype misses 0.58 % of the stations and adds 0.004 %; 99.2 % of the stations both reach have the same fewest transfers.
- `proto-rs` timed its sweep with `Instant::now()`, which panics in `wasm32-unknown-unknown`, so the committed WebAssembly build trapped; the timers now read 0 there.

## 2. The days are the cost

Prototype variants, sum over the 20 bench starts (best of 3), the 200 random starts (one run), and their results against the server:

| Variant | Bench sum | Faster | Random sum | Missing / extra stations (bench, random) | Fewest transfers wrong |
|---|---|---|---|---|---|
| Base (exact, 9 periods = 54 weeks) | 22.4 s | 1.0× | 79.8 s | 0.15 / 0.02 %, 0.26 / 0.54 % | 0.3 %, 1.0 % |
| Trips renumbered by line (exact, layout only) | 21.1 s | 1.06× | 74.4 s | same | same |
| Duration tolerance 2 / 5 / 10 min in pruning | 21.2 / 20.8 / 20.5 s | 1.06–1.09× | 74–76 s | same | same |
| Start departures 06–22 h only | 22.3 s | 1.0× | 76.1 s | 0.55 / 0.02 %, 1.5 / 0.5 % | |
| Start departures 05–10 h only | 16.1 s | 1.4× | 54.0 s | 8 % missing | |
| Trips with < 4 / < 8 day bits dropped | 13.9 / 9.0 s | 1.6 / 2.5× | | 21–65 % missing | |
| **Horizon 18 weeks (3 periods)** | 20.6 s | 1.09× | 77.0 s | 0.20 / 0.02 %, 0.30 / 0.53 % | 0.5 %, 1.0 % |
| **Horizon 12 weeks (2 periods)** | 15.7 s | 1.42× | 61.9 s | 0.26 / 0.02 %, 0.35 / 0.52 % | 0.6 %, 1.2 % |
| **Horizon 6 weeks (1 period)** | 11.8 s | 1.90× | 50.0 s | 0.44 / 0.01 %, 0.59 / 0.51 % | 0.9 %, 1.4 % |
| Weekdays only (periods merged) | 13.5 s | 1.66× | 57.6 s | 0.14 / 0.43 %, 0.26 / 1.6 % | 2.5 %, 2.3 % |
| Weekdays only, trips renumbered | 12.4 s | 1.81× | 53.3 s | as above | |
| No days (a trip that runs at all runs daily) | 8.9 s | 2.5× | 42.0 s | 0.01 / 2.9 %, 0.04 / 6.5 % | 9 %, 8 % |
| Days narrowed per stop (exact: drop the days on which a ride of the trip at least as fast got there) | 24.2 s (base that run: 23.3 s) | 0.96× | | identical | identical |
| No times, no days (time-free) | 0.79 s | 28× | 5.7 s | 0.02 / 18 %, 0.02 / 26 % | 30 % |

"Fewest transfers wrong": stations reached by both whose fewest transfers differ from the server's (the base's own error included).

- Duration slack, layout, start-time sampling and narrowing a ride's days barely matter (the server keeps the fastest ride's days per stop, `TripProgressFlat.fastestDays`, but only to stop rides; narrowing with them saves nothing). **The day masks do**: two rides of one trip on different days can't prune each other, so every distinct day pattern multiplies the work. With 54 weeks of horizon, every timetable change (one is on 2026-12-13, inside this data), seasonal train and engineering-works variant splits the masks.
- A shorter horizon keeps every journey exact within it; what it loses is trains that only run later. The server checked the whole year since B31 (`decisions.md`, 2026-10). 12 weeks gives 1.4×, 6 weeks 1.9×. Whether a station only reachable by a train in March should show in December is the product question.
**On the real engine.** The same change on the server's search (`WeekPeriodDays.PERIODS` 9 → n, nothing else; `dev` with #267, 12 threads, best of 3, the 20 bench starts, compared with the 9-period results):

| Horizon | Sum | p50 / p95 | Faster | Stations missing | One transfer more | Minutes of the shown path identical |
|---|---|---|---|---|---|---|
| 54 weeks (today) | 8,316 ms | 531 / 692 | 1.0× | – | – | – |
| 18 weeks | 8,182 ms | 528 / 689 | 1.02× | 0.05 % | 0.13 % | |
| 12 weeks | 7,012 ms | 440 / 574 | 1.19× | 0.11 % | 0.25 % | 98.7 % |
| 6 weeks | 5,734 ms | 376 / 459 | 1.45× | 0.29 % | 0.60 % | 95.8 % |

In the browser engine (TeaVM, in Node, Europe's browser file, `scripts/bench-browser.mjs`, new searches p50 / p95):

| Horizon | 3 transfers | 5 transfers |
|---|---|---|
| 54 weeks (today) | 1,271 / 2,734 ms | 2,469 / 3,789 ms |
| 12 weeks | 1,181 / 2,134 ms | 2,217 / 3,004 ms |
| 6 weeks | 938 / 1,664 ms | 1,874 / 2,443 ms |

No horizon adds a station. The gain is smaller than in the prototype because the engine's productive limits already cut much of what the days cost; it is still the largest single lever found tonight that changes one constant.

- Merging the periods into weekdays is about as fast as 6 weeks but wrong both ways (false stations, and 2 % one transfer too few), because a train of one period connects with one of another. Not recommended.

## 3. Algorithms from the literature

- The search answers a one-to-all *profile* query (every departure of the day, the duration from the first train), not the one-to-one earliest-arrival query most fast algorithms target. For full-day profiles the published numbers without heavy preprocessing are of the same order as ours: trip-based routing (Witt 2015) 70 ms for London one-to-one profiles, ~190–300 ms for Germany one-to-one; rRAPTOR 922 ms and CSA 466 ms for London. One-to-all from one stop (Witt 2016's prefix trees) takes ~2.1 s per stop on Germany, single-threaded, without day sets. Our 1.24 s single-threaded for Europe at 5 transfers with day sets is in that league.
- Big query speed-ups in the literature come from per-stop precomputation (TB with condensed search trees: microseconds per query, but 23 GB and 14 h of 16-thread preprocessing for Germany) or from target pruning, which a one-to-all search can't use. The precompute report of 2026-12-12 (`backend/data/perf5x/harness/precompute-report.md`) prices our version: ~67 min on 12 threads for all of Europe's starts, 2.2 GB gzipped summaries, valid for a day.
- Sources: [Witt, Trip-Based Public Transit Routing](https://arxiv.org/abs/1504.07149), [Witt, TB with condensed search trees](https://arxiv.org/abs/1607.01299), [Agarwal & Rambha, one-to-many TB](https://arxiv.org/abs/2111.06654).

## 4. What the world adds

From `docs/HOSTING.md` → "Japan, the first feed of world data phase 1": Europe plus Japan has +21 % trips and +23 % stop events, a store of 228.5 instead of 187.7 MB, and 37 MB more idle heap. European searches don't change. Japan's 5-transfer searches reach ~7,150 stations in 0.16–0.63 s on the server and 1.5 s in the browser. At `-Xmx1280m` with #267 and two searches at once nothing failed, but the heap runs close to the limit (985–1,118 MB live after full GCs in one run).

## Recommendations, by value for effort

1. **Decide the day horizon** (product): on the real engine 12 weeks gives 1.19×, 6 weeks 1.45×, both exact within the horizon and never adding a station. One constant (`WeekPeriodDays.PERIODS`), plus `decisions.md` and the tests of the "from today" days (B31). The browser engine shares the class: 6 weeks makes a new 5-transfer search 1.3× faster at p50 and 1.55× at p95 there.
2. **Raise the server heap** to `-Xmx2g` before more world feeds (the VPS has 8 GB, the process used ~1.5 GB).
3. **Browser engine in Rust**, if the browser is where speed matters most: 1.35× from the language alone, more on the real engine's object-heavy code, smaller memory, no GC pauses. A large project; the prototype shows the core in ~450 lines.
4. **Time-free search as an instant preview**: 44 ms for Europe, a first paint of the map (marked as "checking times…") before the exact rounds arrive. Its station set is a superset: the exact search only ever removes stations.
5. Not worth it: start-time sampling, duration slack, dropping rare trains, merging periods into weekdays, layout tweaks.

## Reproduce

From the repo root, with the store and oracles in `backend/data/radical/` (local, gitignored):
- export: compile `harness/*.java` against the backend classes (`backend/data/perf5x/harness/cp.txt` is the classpath), then `FlatExport <store.bin> 2026-12-12 backend/data/radical/flat`
- export with the 4-week masks: add `4w` after the output dir (writes `FL28`)
- Rust: `cargo build --release` in `proto-rs/` (Rust 1.100, GNU host), then `proto <flat dir> <starts> <out|-> <reps> [maxT [fromH toH [minDayBits]]]`; switches as environment variables: `PROTO_PERIODS=n`, `PROTO_WEEKDAYS`, `PROTO_NODAYS`, `PROTO_TOL_MIN=n`, `PROTO_REORDER`, `PROTO_STATIC`, `PROTO_NARROW`
- all variants: `variants.sh <out> <1|2|3>` from `backend/data/radical/`
- WebAssembly: `cargo build --release --target wasm32-unknown-unknown` in `proto-rs-wasm/`, `mvn process-classes` in `proto-teavm/`, then `node bench-wasm.mjs <rust|teavm> <wasm> <flat dir> <starts> <reps>`
