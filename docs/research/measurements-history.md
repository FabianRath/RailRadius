# Measurements of earlier versions

Taken out of [HOSTING.md](../HOSTING.md): these measure code that has since been replaced or removed (the legacy
and Java search engines, TeaVM, idle rounds, earlier layouts of the store). Kept for the numbers that
[decisions.md](../decisions.md) cites; nothing here is kept up to date.

## Measurements (2026-10-08)

Full data: 49 feeds, 34,081 stations, cache 649 MB. Windows 10 dev machine, 12 cores, Java 25, G1.

| Test | Result |
|---|---|
| Startup from cache | 48 s (re-measured 2026-10-09: reading the cache ~25 s, search timetables 21 s). Live heap after a full GC: **2.85 GB** |
| Raw result cache | ~25 MB per 5-transfer result, at most 30 entries (`raw-max-entries`), so ≤ ~0.75 GB |
| Full parse of all zips (only on the dev machine) | 6¼ min (8.4 min on 2026-11-28's zips; 4.9 min since #137, see [HOSTING.md](../HOSTING.md)), peak working set 4.5 GB, at most 3.6 GB live after a GC |
| 15 hubs × 5 transfers, 3 at a time, `-Xmx12g` | OK, 106 s |
| same, `-Xmx6g` | OK, 57 s, but 16 full GCs: at the limit |
| same, `-Xmx5g` | OutOfMemoryError |
| same, `-Xmx4g` | OutOfMemoryError, app stuck in GC |

Rule of thumb for the legacy engine (S25 replaces it): ~3 GB for the data (~1.7 GB since S16) plus ~1 GB per 5-transfer search running at the same time. Since S15 the search gate runs at most `search.gate.permits` (2) searches at once and queues up to 6 more, so peak heap is about the data plus 2 GB plus the result cache.

## Search gate test (S15, 2026-10-09)

Full data, `-Xmx9g`, G1, warmer on, gate at 2 permits and 6 queued. 5 clients at the same time, each streaming 6 searches over the 20 starts of `bench-stations.txt` (alternating 4 and 5 transfers), plus one client that closes its 5-transfer stream after 4 s.

| Measure | Result |
|---|---|
| Outcome | No OutOfMemoryError, all 30 streams ended with `done`, none turned away. 1.5 min in all |
| Searches | 22 by visitors, never more than 2 at once. Queue waits 0.5–44 s (median ~9 s); a stream's time includes its wait, up to 50 s |
| Warmer | 2 warmed with a free permit, 13 skipped because none was free |
| Closed client | Its stream stopped 1 s after the client left; nothing stored |
| Live heap after the run (`bench.sh memory`) | 3,243 MB, with 22 stored results in the raw cache |
| Peak working set | 9.5 GB: G1 grows the heap towards `-Xmx` |

## Slowest search and the search deadline (S33, 2026-10-18)
Full data, `-Xmx3g`, compact object headers, warmer off, admin token, dev machine (12 processors). Every start of the `full` set in `bench-stations.txt`, 0–5 transfers, a fresh search each; the `done` event's `calculationTimeMs`, ms:

| Transfers | wait 0–180 p50 / p95 / max | wait 0–360 p50 / p95 / max |
|---|---|---|
| 0 | 7 / 18 / 245 (first search, cold JIT) | 6 / 13 / 17 |
| 1 | 38 / 126 / 274 | 42 / 91 / 97 |
| 2 | 147 / 325 / 561 | 178 / 365 / 566 |
| 3 | 392 / 807 / 860 | 526 / 1,178 / 1,239 |
| 4 | 922 / 1,482 / 1,618 | 1,234 / 2,067 / 2,297 |
| 5 | 1,457 / 2,174 / 2,384 | 1,755 / 3,332 / 3,459 |

The slowest search is 5 transfers at the maximum wait (360 min) from a big hub (Bruxelles-Midi, Stockholm, Paris, London): 2.7–3.5 s alone, 3.6–4.5 s of search time with both permits busy. A higher minimum wait makes it faster (Bruxelles-Midi, 5 transfers, min 30 / 120 / 300 min: 2.6 / 2.0 / 1.1 s). On the server's 4 vCores that is ~7–9 s at worst (S25's CPU table: ~1.4× slower), so `search.deadline-ms` is 30 s.

## Search cost and the wait at changes (S34, 2026-10-18)
The rate-limit costs (1, 1, 5, 17, 40, 65 for 0..5 transfers) are the S13 baselines' stream p50 at the default 0–180 min wait in ~100 ms units, measured on the engine before S18 (`-Xmx12g`, same dev machine). Today's engine is ~4.5× faster, but its S33 p50s at 0–180 (7, 38, 147, 392, 922, 1,457 ms) in units of 1,457 / 65 ≈ 22 ms give 0.3, 1.7, 6.6, 17.5, 41, 65: the same shape, so the table stays as relative weights and the budget keeps its meaning. Only the wait was re-priced.

Measured like S33 (same server settings, the 20 `full` starts, a fresh search each, `calculationTimeMs`), 3–5 transfers per wait window; p50 / p95 in ms, and the mean relative to 0–180:

| Wait (min) | 3 transfers | 4 transfers | 5 transfers | Mean vs 0–180 (3 / 4 / 5) |
|---|---|---|---|---|
| 0–60 | 301 / 583 | 654 / 1,036 | 1,089 / 1,600 | 0.75 / 0.70 / 0.70 |
| 0–120 | 382 / 644 | 832 / 1,268 | 1,286 / 1,959 | 0.89 / 0.86 / 0.86 |
| 0–180 | 445 / 803 | 992 / 1,499 | 1,460 / 2,311 | 1 |
| 0–240 | 492 / 861 | 1,058 / 1,647 | 1,551 / 2,435 | 1.11 / 1.11 / 1.07 |
| 0–300 | 528 / 950 | 1,136 / 1,926 | 1,661 / 2,780 | 1.21 / 1.21 / 1.17 |
| 0–360 | 562 / 1,072 | 1,201 / 2,045 | 1,839 / 3,153 | 1.30 / 1.29 / 1.29 |
| 60–360 | 488 / 867 | 962 / 1,711 | 1,385 / 2,460 | 1.06 / 1.05 / 1.04 |
| 120–360 | 419 / 769 | 855 / 1,424 | 1,245 / 2,070 | 0.95 / 0.92 / 0.89 |
| 180–360 | 364 / 694 | 750 / 1,239 | 1,071 / 1,722 | 0.81 / 0.77 / 0.74 |

The time grows about linearly with the max wait, the same for 3–5 transfers (fit: ×(max + 340) / 520), so a search costs the table's value × (max wait + 360) / 540, rounded, at least 1: 1, 1, 7, 23, 53, 87 at 0–360 (measured p50 in 22 ms units: –, –, 8, 25, 53, 82) and 1, 1, 3, 11, 27, 43 at 0–0. A higher minimum wait is faster too (180–360: ~0.77), but not linearly (most of the drop is in the first hour); it is not priced in, which only overcharges.

Full data (fresh-parse store), `-Xmx3g`, compact object headers, warmer off, port 8081, both builds run from their classes on a fresh app, alternating (HEAD = the growth step below). Results are byte-identical to the goldens (`SearchSnapshot`, gtfs-mini, dev and full).

| Measure | How | Result |
|---|---|---|
| Scratch per search | the `Search stats (compact)` line, Stockholm 5 transfers | **171 MB** (HEAD: 183 MB), labels 32.8 MB (35.3) |
| Held during a search | `bench.sh held`'s method, sampled every 0.3 s, Stockholm, fresh app | **193, 194, 192 MiB** (HEAD: 223, 207 MiB). Target ≤ 200 MiB met. Without releasing ridden boardings: 193, 200, 197 MiB; with char minutes in the scratch only: 203, 206 MiB |
| Trip progress slots, Stockholm 5 transfers | temporary counters | 2.93 M allocated, 2.57 M ever recorded. Allocating from a trip's first boarded stop would need 6.47 M (334 k trips boarded earlier in a later round get a new block), so it was not done |

Search time (`bench.sh times full`, two runs each, ms):

| Transfers | p50 new | p50 HEAD | p95 new | p95 HEAD |
|---|---|---|---|---|
| 0 | 6, 7 | 8, 6 | 16, 16 | 24, 17 |
| 1 | 38, 39 | 41, 40 | 134, 119 | 184, 119 |
| 2 | 139, 141 | 135, 138 | 316, 347 | 407, 342 |
| 3 | 374, 392 | 449, 397 | 801, 810 | 894, 823 |
| 4 | 914, 876 | 963, 904 | 1,451, 1,380 | 1,529, 1,362 |
| 5 | 1,355, 1,420 | 1,581, 1,348 | 2,276, 2,158 | 2,242, 2,237 |

## Rust engine on the server against the Java search (#337, 2026-12-20)
Full data store of 2026-12-18 (51 zips, Japan included), today 2026-12-20, the 19 `full` starts that the store holds, 4-week horizon, `-Xmx2g -XX:+UseCompactObjectHeaders` as on the server, warmer off, one fresh app per column, dev machine (Ryzen 5 3600XT, 12 threads, 3–4 % busy with other programs between runs). Rust: `dev` at a20e8ac with its library. Java: the jar of `ea44abd`, the last commit with the Java search, started without the library, so it falls back to it. Both found the same stations for every start and transfer count (356,606 at 5 transfers).

`bench.sh times full`, fresh searches, sum and p50 / p95 over the starts, ms. Java's columns: all 12 processors; `-XX:ActiveProcessorCount=4` and `=1`; and all processors with the common pool's parallelism 0. None of the last three keeps Java on one thread, see the CPU table below.

| Transfers | Rust | Java, 12 | Java, 4 | Java, 1 | Java, pool 0 |
|---|---|---|---|---|---|
| 3 | 11,666 (655 / 1,402) | 4,311 (218 / 666) | 5,887 (304 / 716) | 8,369 (436 / 1,044) | 6,408 (353 / 836) |
| 4 | 19,814 (1,189 / 1,999) | 6,464 (399 / 644) | 9,306 (580 / 897) | 13,435 (812 / 1,354) | 10,570 (664 / 1,009) |
| 5 | 21,749 (1,396 / 2,003) | 6,945 (427 / 637) | 10,243 (638 / 943) | 14,792 (910 / 1,411) | 11,790 (729 / 1,111) |

A second Rust run gave the same (5 transfers 22,140, p50 / p95 1,389 / 2,093 ms). Replays from the result cache are the same for both (5 transfers p50 / p95 37–41 / 50–59 ms). A burst of 8 fresh 5-transfer searches at once (S25's starts, horizon `all` so none is cached; 2 permits) finished after 7.9 s on Rust (8.0 s in the second run), against 4.2 s for Java on 12 processors, 5.6 s on 4, 9.6 s on 1 and 6.1 s with pool 0.

The JVM's CPU time per search over its wall time (1.0 = one thread busy; 5-transfer searches from Wien, Paris Nord, München, Zürich, Bruxelles-Midi on a fresh app after one small search; it includes GC, JIT and sending the stations):

| | Wall, ms | CPU, ms | CPU / wall |
|---|---|---|---|
| Rust | 1,408–2,099 | 1,468–2,438 | 1.00–1.19 (1.62 on the first) |
| Java, pool 0 | 768–1,536 | 1,797–6,297 | 2.34–4.10 |
| Java, 12 | 475–1,484 | 3,063–11,516 | 6.03–7.76 |

So the Rust engine is slower on the server because it searches on one thread while the Java search split each search over the cores: on 4 processors a search takes ~2.2× as long and a burst ~1.4×, and with 2 permits Rust leaves 2 of the server's 4 vCores idle. It is not slower per unit of work: it spends about as much CPU per search as the Java search with the common pool off, and about half of what the default Java search spends. `-XX:ActiveProcessorCount=1` and pool 0 did not make the Java search single-threaded (2.3–4.1 cores busy), so these runs give no single-thread comparison. On Linux the gap is the same, see below.

Memory (`bench.sh memory` and the process's working set; Windows' name for the resident set, RSS):

| | Rust | Java (12 processors) |
|---|---|---|
| Live heap after start | 624 MB | 652 MB |
| Working set after start | 1,250 MB | 1,314 MB (after the first search) |
| After the first search | 1,441 MB working set: the engine's copy of the store, made then in 225 ms, adds ~190 MB off the heap | — |
| After `times full` and the burst | 641 MB live heap, 1,689 MB working set (peak 1,742 MB) | 930 MB live heap, 1,898 MB working set (peak 1,906 MB) |

The Java search held its two permits' scratch (~290 MB) on the heap; the Rust engine holds its scratch and copy off it. `-Xmx2g` plus the copy stays below 2 GB of working set, well inside the server's 8 GB, and no search failed.

### On Linux (WSL2, Ubuntu 26.04)
The same machine, store, starts and settings in WSL2 with Ubuntu 26.04.1 (the server's release; 12 threads, 7.9 GB), OpenJDK 25.0.5, the Linux library built with Rust 1.100.1 as CI builds it, data in the Linux file system. Same stations as on Windows for every start and transfer count. Fresh searches, sum and p50 / p95 over the 19 starts, ms:

| Transfers | Rust | Java, 12 | Java, 4 |
|---|---|---|---|
| 3 | 7,455 (184 / 1,296) | 3,025 (82 / 484) | 4,102 (93 / 731) |
| 4 | 13,013 (595 / 1,767) | 5,037 (242 / 682) | 6,881 (317 / 922) |
| 5 | 14,477 (732 / 1,814) | 5,742 (293 / 849) | 7,825 (398 / 1,052) |

Burst of 8: Rust 7.1 s, Java 5.0 s on 12 processors and 5.8 s on 4. CPU / wall per large search: Rust 1.05–1.13 (1.79 on the first), Java 6.5–9.1 on 12 and 3.1–4.8 on 4. Searches run faster on Linux than on Windows for both (5-transfer p50 about half), but the gap stays: on 4 processors Rust takes ~1.8× as long at p50, ~1.7× at p95 and ~1.2× for the burst.

Resident set (`VmRSS`, peak `VmHWM` in brackets): after start Rust 1,368 MB, Java 1,414 MB; after `times full` and the burst Rust 2,594 MB (2,684), Java 2,311–2,352 MB. On Linux Rust ends ~250 MB above Java, unlike on Windows: glibc's malloc, which the engine's allocations go to, keeps freed memory in arenas per thread (up to 8 per core). With `MALLOC_ARENA_MAX=2` Rust ended at 2,161 MB (2,253) at the same speed (5 transfers p50 / p95 708 / 1,953 ms, burst 7.8 s). Either way it fits the server's 8 GB.

### With threads in the search (#341, 2026-12-21)
The same Linux setup, store and starts, today 2026-12-21, one fresh app per row, the warmer off, the 19 starts at one transfer count after the other. WSL had been updated since the day before (3.0.5, kernel 6.18.58) and everything ran slower than then, so the Java search and the engine before #341 were measured again the same evening; compare within this table only. All found the same stations (335,783 at 5 transfers, fewer than the day before because the 4 weeks moved on a day). Sum and p50 / p95, ms:

| Transfers | Rust before, one thread | Java, 4 | **Rust, 4** | Rust, 12 |
|---|---|---|---|---|
| 1 | – | 1,394 (43 / 415) | 1,008 (31 / 441) | – |
| 2 | – | 2,406 (109 / 350) | 1,635 (74 / 232) | – |
| 3 | 10,649 (524 / 1,352) | 5,277 (260 / 637) | 4,117 (218 / 508) | 4,195 (195 / 891) |
| 4 | 16,478 (1,043 / 1,638) | 8,080 (501 / 832) | 6,395 (390 / 651) | 5,010 (306 / 483) |
| 5 | 18,263 (1,162 / 1,773) | 9,299 (571 / 889) | 7,632 (446 / 814) | 5,620 (340 / 513) |
| Burst of 8 | 6,834 | 4,976 | 3,281 | 2,679 |
| Resident set at the end | 2,359 MB | 1,797 MB | 2,489 MB | 2,593 MB |

On 4 processors the Rust engine is now faster than the Java search, by ~20 % at p50, ~8 % at p95 and ~35 % for the burst. Earlier runs the same evening gave Java 570 / 933 ms with a burst of 5.3 s, and Rust 450 / 669 ms with 3.1 s. Part of the gain is not from threads: the transfer windows' queues are kept from station to station, which also makes the browser engine faster (Node, Europe's file, 6 starts, 5 transfers p50 / p95 1,436 / 2,156 → 1,237 / 1,896 ms).

`MALLOC_ARENA_MAX=2` saves only ~110 MB now (2,379 MB; 5 transfers 461 / 703 ms, burst 3.4 s), so the service does not set it; the resident set fits the server's 8 GB either way.

Results: `SearchSnapshot` strict dumps of the 19 starts at 0–5 transfers (today 2026-12-20) are byte-identical to the engine's before #341, on 4 and on 12 threads.

## Productive limits and parallel riding (2026-12-12)
Full data parsed fresh on 2026-12-12 (502,106 trips, 6.5 M stop events, 37,307 stations), today 2026-12-12, the 20 `full` starts of `bench-stations.txt`, wait 0–180 min, no journey limit. Server numbers are in-JVM searches (`CompactReachabilitySearch.search`, no stream, no deadline), best of 3 per start, `-Xmx6g`, compact object headers, dev machine (Ryzen 5 3600XT, 6 cores, 12 threads); fewer processors with `-XX:ActiveProcessorCount`, one thread with a common pool of parallelism 1. Base: `dev` at 25960e9. Sum and p50 / p95 over the 20 starts, ms:

| Search | Base | New | Faster |
|---|---|---|---|
| 5 transfers, 12 threads | 20,558 (1,346 / 1,643) | 8,477 (539 / 709) | 2.4× |
| 4 transfers, 12 threads | 14,507 (975 / 1,308) | 8,033 (523 / 699) | 1.8× |
| 3 transfers, 12 threads | 6,919 (424 / 730) | 4,899 (309 / 504) | 1.4× |
| 5 transfers, 4 processors (the server has 4 vCores) | 26,894 (1,694 / 2,174) | 12,120 (776 / 1,027) | 2.2× |
| 5 transfers, 1 thread | 38,982 (2,528 / 3,126) | 19,713 (1,241 / 1,639) | 2.0× |

The 3- and 4-transfer rows were measured again on 2026-12-13, on an otherwise idle machine, with limits counted from 5 transfers for every search (decisions.md): such searches prune less than with limits counted from their own maximum, which gave 3 transfers 2,791 ms (2.4×). A second run that day: 5 transfers base 21,251, new 8,470 (12 threads), new 13,934 on 4 processors; 3 transfers base 6,919, new 5,222. Run-to-run spread is about ±8 %.

Browser engine in Node on Europe's browser file, p50 / p95 per transfer count, ms. "Page" is what the page does: a new search, then `continueSearch` until no round is left, as `engine-worker.js` does while it waits, then the count raised by one (`idle-bench`, a scratch script); `bench.sh browser` raises the count right after a search, before any round ran in between:

| Transfers | Base new search | New new search | Base rounds while waiting | New rounds while waiting | Base raised at once | New raised at once |
|---|---|---|---|---|---|---|
| 1 | 69 / 320 | 64 / 289 | 4,862 / 6,695 | 2,396 / 3,637 | 59 / 266 | 60 / 258 |
| 2 | 398 / 1,227 | 384 / 1,235 | 4,602 / 5,878 | 2,099 / 2,894 | 290 / 939 | 279 / 971 |
| 3 | 1,196 / 2,887 | 1,294 / 2,784 | 3,379 / 4,246 | 1,115 / 1,286 | 859 / 1,713 | 964 / 1,746 |
| 4 | 3,031 / 5,125 | 2,296 / 3,650 | 1,824 / 2,252 | 236 / 305 | 1,733 / 2,286 | 978 / 1,129 |
| 5 | 4,973 / 6,969 | 2,515 / 4,265 | – | – | 1,885 / 2,278 | 349 / 420 |

Measured 2026-12-13, both engines one after the other on an otherwise idle machine. A count raised after the rounds while waiting answers in under 0.1 s, before and now. With limits counted from 5 transfers, a new search with up to 3 transfers is no faster than before (p50 +8 %, p95 −4 %), but the rounds that follow while waiting take a third of the time, so the engine holds all 5 transfers sooner: the p50s of a new 3-transfer search and its rounds while waiting add up to 2.4 s instead of 4.6 s, of a 4-transfer one to 2.5 s instead of 4.9 s.

Where the time went: on one thread, choosing the boardings (the transfer windows and their day queues) took ~60 % of a large search and riding ~10 %. Few rides lead to a candidate: from Wien Hbf at 5 transfers, without limits, 15,909 of the last round's 2.1 M rides offered one; with them, rounds 0–5 boarded 6,621 / 26,930 / 527,926 / 2,435,685 / 1,132,127 / 83,313 rides, of which 892 / 6,553 / 23,287 / 30,226 / 20,528 / 11,106 lay on some candidate's path. `ProductiveLimits` takes the last round from 2.1 M to ~80 k rides and halves the boardings of a large search; it cannot do much better, since in the earlier rounds most stations are still unreached: given each station's final first time as its threshold beforehand, the round before the last still kept 0.95 M of 1.13 M boardings with the station-level limits and 0.38 M with limits counting each arrival's wait window. The rest of the gain: riding, grouping and the trip slots in parallel (`RoundRiding`), a station scans only the departures its arrivals catch, the trip's next stop is read once per departure, day queues skip empty days, ride minutes and twin bits precomputed in the store, and twin-free rides skip the twin scan.

Results (`SearchSnapshot` same result, the 20 starts at 0–5 transfers, limits counted from 5 transfers): 2,635,430 of 2,640,320 paths identical, none lost, 13 new (a station that gained a path with more transfers), 843 faster, 1,953 as fast on other trains or days, 2,094 slower, at most 30 min (median 11); 0–2 transfers are all identical (with limits counted from each search's own maximum: 2,631,743 identical, 17 new, 1,894 faster, 3,508 as fast, 3,175 slower, all of these on more days than before, median 9 min: see decisions.md). A 5-transfer result cut to fewer transfers equals a fresh search with them: 200 (start, transfers) pairs of 40 random starts, 0 differ (32 with limits counted from each search's maximum). The fastest candidate per station and round is never slower (1,049,100 compared, 29 faster, 13 new). gtfs-mini's strict snapshots stay byte-identical.

Memory: the store +21 MB (135.7 → 157.0 MB: ride minutes per event, twin bits, the networks), its load from the cache file 0.96 → 1.13 s; a search's scratch after the 20 starts 212 → 262 MB (Stockholm's search stats line: the limits, 13 MB of board limits as chars, and `RoundRiding`'s rows, ~22 bytes per boarding); the browser file is unchanged.

## Raising the transfer count in the browser (#187, 2026-11-29)
The browser engine keeps its last search open up to 5 transfers and runs its remaining rounds while the worker waits, so a search that differs only in its transfer count goes on from where the last one stopped. `scripts/bench.sh browser` on the full data's browser file (`gtfs-store.bin`, data version `4317713fbe7ae0ec`, 34,747 stations; wait 0–180 min, Node 24, dev machine), against the engine of `main` before #194 built in a worktree, two runs each; p50 / p95 in ms.

The 20 `full` starts:

| Transfers | Fresh, before | Fresh, resumable | Raised from one fewer |
|---|---|---|---|
| 0 | 9 / 56 | 6 / 51–52 | 6 / 33 |
| 1 | 98 / 363–376 | 94–96 / 353–357 | 83–87 / 313–316 |
| 2 | 456–458 / 1,309–1,330 | 467–489 / 1,327–1,341 | 357–408 / 1,050–1,068 |
| 3 | 1,402–1,413 / 3,188–3,197 | 1,441–1,520 / 3,168–3,256 | 1,084–1,114 / 1,930–1,943 |
| 4 | 3,343–3,409 / 5,602–5,677 | 3,449–3,495 / 5,735–5,817 | 2,094–2,155 / 2,831–2,849 |
| 5 | 5,603–5,680 / 8,161–8,315 | 5,767–5,857 / 8,350–8,614 | 2,207–2,237 / 2,932–2,972 |

The 5 `dev` starts (Austria, Hungary, Slovakia), same file:

| Transfers | Fresh, before | Fresh, resumable | Raised from one fewer |
|---|---|---|---|
| 0 | 6 / 89 | 3 / 81–84 | 2 / 7 |
| 1 | 26 / 124–125 | 21–23 / 122–126 | 21–27 / 78–82 |
| 2 | 235–240 / 705–727 | 231–242 / 742–775 | 209–215 / 519–534 |
| 3 | 849–895 / 2,202–2,270 | 857–879 / 2,197–2,240 | 704–707 / 1,558–1,596 |
| 4 | 2,277–2,319 / 4,457–4,619 | 2,232–2,318 / 4,388–4,499 | 1,483–1,513 / 2,380–2,435 |
| 5 | 4,350–4,531 / 6,530–6,708 | 4,226–4,320 / 6,419–6,597 | 2,166–2,191 / 2,391–2,431 |

- **Cost per search: ~3 %** on the `full` starts (p50 +2–8 % at 3, +3–4 % at 4 and 5), none measurable on the `dev` starts. A search now records its last round's rides too (each round but the 5th), but a 5-transfer search always did, so nothing grows beyond what one of those reaches.
- **Gain** (`full` starts, p50): raising by one runs one round instead of all: −60 % at 5, −37 % at 4, −22 % at 3, −16 % at 2. After the worker's idle rounds have finished, a raise is cut from the finished result and answers at once.
- **Memory** (`dev` starts): live heap after a GC in Node, after three searches with 1 transfer: 186 MB before, 187 MB resumable; after their idle rounds to 5: 379 MB, the same as before after a 5-transfer search. The worker now always holds the scratch of a 5-transfer search (pooled anyway once one ran) plus its result; the peak is unchanged.
- **Idle work** (`dev` starts): after a 1-transfer search the idle rounds to 5 took 3.5–6.7 s of the worker's thread. A request in the meantime waits for at most the round that is running.

## Scratch grows by an eighth, drop flags as bits (S23, partly done, 2026-10-10)
Full data (fresh-parse store, S26), `-Xmx3g`, compact object headers, warmer off, port 8081, both builds run from their classes on a fresh app, alternating, two runs each (HEAD = the rides step below). Results are byte-identical to the goldens (`SearchSnapshot`, dev and full).

| Measure | How | Result |
|---|---|---|
| Used vs. allocated, Stockholm 5 transfers | temporary log at HEAD | arena 1.23 M of 1.79 M labels, rides 1.24 M of 1.51 M, trip progress 2.98 M of 3.78 M slots (5.80 M events), 5.88 M drop flags as bytes: ~43 MB unused |
| Scratch per search | the `Search stats (compact)` line, Stockholm 5 transfers | **182 MB** (HEAD: 218 MB), labels 34.9 MB (50.5) |
| Held during a search | `bench.sh held`'s method, sampled every 0.3 s, Stockholm, fresh app | **215, 209 MB** (HEAD: 232, 232 MB). Target ≤ 200 MB not met |

Search time (`bench.sh times full`, two runs each, ms). Both builds were slower on this machine this time than in the runs below, so compare only within the table:

| Transfers | p50 new | p50 HEAD | p95 new | p95 HEAD |
|---|---|---|---|---|
| 0 | 10, 8 | 9, 8 | 20, 20 | 20, 20 |
| 1 | 67, 64 | 66, 65 | 128, 116 | 134, 123 |
| 2 | 219, 215 | 228, 223 | 449, 497 | 436, 469 |
| 3 | 611, 637 | 620, 601 | 1,242, 1,222 | 1,269, 1,236 |
| 4 | 1,455, 1,466 | 1,443, 1,429 | 2,214, 2,433 | 2,215, 2,313 |
| 5 | 2,261, 2,183 | 2,159, 2,200 | 3,543, 3,595 | 3,752, 3,650 |

## Rides instead of labels per arrival (S23, partly done, 2026-10-10)
Full data, `-Xmx3g`, compact object headers, warmer off, `data/gtfs-store.bin`, port 8081, both builds run from their classes on a fresh app, alternating, two runs each (HEAD = the dead-boardings step below). Results are byte-identical to S22 (`SearchSnapshot`, dev and full) with the same 16,975,551 stop arrivals and 9,231,942 boardings for Stockholm.

| Measure | How | Result |
|---|---|---|
| Scratch per search | the `Search stats (compact)` line, Stockholm 5 transfers | **218 MB** (360 MB): labels 50.5 MB (255.6), trip progress 79, grouped arrivals with their drop flags 49, rides 36 |
| Labels | arena peak | **1.24 M** (6.97 M): after a round's trim ~0.1 M are left, plus ~1.0 M arrivals boarded from and ~0.13 M candidates. 1.24 M is just over the 1.20 M growth step, so the arena has 1.8 M places |
| Held during a search | `bench.sh held`'s method, sampled every 0.3 s, Stockholm, fresh app | **252, 252 MB** (HEAD: 385, 363 MB). Target ≤ 200 MB not met |

Search time (`bench.sh times full`, two runs each, ms):

| Transfers | p50 new | p50 HEAD | p95 new | p95 HEAD |
|---|---|---|---|---|
| 0 | 7, 7 | 6, 7 | 17, 18 | 19, 16 |
| 1 | 40, 41 | 39, 42 | 124, 167 | 141, 140 |
| 2 | 140, 141 | 141, 146 | 354, 352 | 382, 339 |
| 3 | 392, 417 | 441, 419 | 796, 869 | 850, 788 |
| 4 | 984, 1,008 | 1,063, 1,031 | 1,461, 1,483 | 1,559, 1,430 |
| 5 | 1,444, 1,550 | 1,511, 1,493 | 2,377, 2,362 | 2,535, 2,364 |

## Dead boardings dropped (S23, partly done, 2026-10-10)
Full data, `-Xmx3g`, compact object headers, warmer off, `data/gtfs-store.bin`, port 8081. S23 and S21 (HEAD) jars run alternately on a fresh app, two runs each. Results are byte-identical to S22 (`SearchSnapshot`, dev and full).
| Measure | How | Result |
|---|---|---|
| Boardings, Stockholm 5 transfers | the `Search stats (compact)` line | **9.2 M** (S21: 21.5 M); at most 3.5 M per round (9.8 M), ~42 MB held until ridden (~118 MB). Same 16,975,551 stop arrivals |
| Scratch per search | the same line | Stockholm **360 MB**, unchanged: the arena peaks at 6.97 M labels (7.8 M), which needs the same 9.08 M capacity |
| Held during a search | `bench.sh held`'s method, sampled every 1 s, Stockholm, fresh app | **349, 396 MB** (S21: 460, 436 MB). Samples are seconds apart, so it varies between runs |

Search time (`bench.sh times full`, two runs each, ms):

| Transfers | p50 S23 | p50 S21 | p95 S23 | p95 S21 |
|---|---|---|---|---|
| 0 | 6, 6 | 6, 6 | 17, 17 | 18, 18 |
| 1 | 39, 37 | 40, 39 | 111, 117 | 128, 129 |
| 2 | 135, 145 | 152, 142 | 326, 374 | 337, 366 |
| 3 | 402, 432 | 438, 412 | 883, 803 | 923, 918 |
| 4 | 1,019, 1,005 | 1,116, 1,082 | 1,489, 1,488 | 1,790, 1,677 |
| 5 | 1,422, 1,477 | 1,759, 1,752 | 2,252, 2,333 | 2,751, 2,681 |

## Legacy engine deleted (S21, 2026-10-10)
Full data, `-Xmx3g`, compact object headers, warmer off, started from a binary cache the S21 jar wrote from the zips. Compared with the S22 jar on the same file and machine where noted. Results: the S21 jar on the S22 binary cache gives the S22 dump byte for byte, and the S21 and S22 jars parsing the same zips give byte-identical dumps (dev and full).
| Measure | How | Result | S21 target |
|---|---|---|---|
| Startup | log `Started … in` | **3.0 s** (reading the file ~0.2 s) | ≤ 3 s |
| Idle live heap | `bench.sh memory` | **405 MB** (S22 jar: 416 MB); ~300 MB after the GCs in `gc.log` | ≤ 1.0 GB |
| Startup peak | `gc.log`, largest heap before a GC until `Started` | **~450 MB** | ≤ 1.5 GB |
| Held during a search | `bench.sh held`, Stockholm, 5 transfers, fresh app | **331 MB** (S22 jar: 333 MB); scratch 360–364 MB per the log | ≤ 200 MB, not met (see `decisions.md`) |
| One stored result | the `Search stats (compact)` line, 5 transfers | **1.6–2.0 MB** | ≤ 3 MB |
| Search time, 5 transfers | `bench.sh times full` | p50 **1,698 ms**, p95 **2,663 ms** (0–4 transfers: p95 16, 108, 313, 852, 1,626 ms) | p50 ≤ 1.5 s not met, p95 ≤ 3 s |
| Full parse of all zips (dev machine) | log | 5.6 min loading, 7 min to `Started` (S22 jar: the same) | – |

## Compact engine memory (S22, 2026-10-10)
Full data, compact engine, compact object headers, warmer off, started from `data/gtfs-store.bin`, against the S20 jar on the same machine. Results are byte-identical to S20 (`SearchSnapshot`, dev and full).
| Measure | How | Result |
|---|---|---|
| Scratch per search | the `Search stats (compact)` log line | Stockholm **360 MB** (S20: 447 MB), the other large starts 268–274 MB (338–352 MB). Labels 28 instead of 30 bytes and no `next` link per label, trip progress only for reached trips (~3.4 M of 5.8 M events at most) |
| Boardings held during a round | 3 ints instead of 20 bytes each | Up to 9.8 M per round (Stockholm, round 5): ~118 MB instead of ~197 MB, outside the scratch |
| Held during a search | `bench.sh held`, 5 transfers, fresh app (`-Xmx6g`), twice | Stockholm **331 MB** (S20: 492–580 MB), München **327 MB** (427 MB) |
| 4 concurrent 5-transfer searches, 4 permits, `-Xmx3g` | Stockholm, Bruxelles-Midi, København, Roma at once | All `done` in 4.3–5.9 s, no full GC, largest heap before a GC 2,839 MB; live heap afterwards **1,577 MB** (4 scratches, 4 results). S20: all `done` too (its idle heap is 294 MB), but with a full GC at 3,072 MB |
| The same at `-Xmx2g` | as above | All `done` in 4.7–6.4 s, one full GC. S20: one search ran out of memory and its stream hung (B38) |
| The same at `-Xmx1400m` (24-byte labels, see `decisions.md`) | as above | Stockholm ran out of memory and its stream got the `error` event; the other three `done`; live heap afterwards 1,170 MB (3 scratches: the failed one is dropped) |

Search time (`bench.sh times full`, S22 and S20 alternating, two runs each, ms):

| Transfers | p50 S22 | p50 S20 | p95 S22 | p95 S20 |
|---|---|---|---|---|
| 0 | 4, 4 | 5, 4 | 15, 11 | 12, 12 |
| 1 | 37, 36 | 38, 37 | 72, 77 | 78, 81 |
| 2 | 142, 140 | 141, 143 | 310, 312 | 281, 292 |
| 3 | 456, 405 | 402, 425 | 917, 884 | 886, 888 |
| 4 | 1,058, 1,070 | 1,075, 1,147 | 1,600, 1,639 | 1,625, 1,690 |
| 5 | 1,767, 1,628 | 1,660, 1,817 | 2,643, 2,673 | 2,522, 2,754 |

The same within the noise between runs (up to ~5 %). 120 searches at 2 and 3 transfers with other wait windows (two runs each): 8.0–8.1 s and 23.1–23.4 s in all, S20 8.1–8.3 s and 23.7–24.1 s.

## Binary cache (S20, 2026-10-10)
Full data, compact engine, `-Xmx3g`, compact object headers, warmer off, started from `data/gtfs-store.bin` (written by the first start from the JSON cache: 5.3 s, most of it hashing the 650 MB JSON). Results are byte-identical to S19 (`SearchSnapshot` on dev and full data from the binary cache; the API's station search, station, `/stats`, POST and `/journey` answers equal those of a JSON start).
| Measure | How | Result |
|---|---|---|
| Startup | log `Started … in` | **2.8–2.9 s** in all (S19: 38–39 s). Reading the file 142–151 ms, filling the graph and the station search index ~0.9 s |
| Idle live heap | `bench.sh memory`; `gc.log` full GC | **327 MB**; 294 MB after the full GC (S19: 1,542 MB): no trips, connections or services in the graph |
| Startup peak | `gc.log` (largest heap before a GC until `Started`), and a start at `-Xmx440m` (1.5 × 294 MB) | 365 MB, 1.24 × live. At `-Xmx440m` it starts without a full GC and answers a 1-transfer search. Peak working set 657 MB |

## Journeys and result cache on the store (S19, 2026-10-10)
Full data, compact engine (`--railradius.search.engine=compact`), `-Xmx3g`, compact object headers, warmer off. Results are byte-identical to S18 (`SearchSnapshot`, gtfs-mini, dev and full).
| Measure | How | Result |
|---|---|---|
| Startup | log `Started … in` | 38–39 s at `-Xmx3g`: only the timetable store (13 s) is built, no `SearchTimetables` |
| Idle live heap | `bench.sh memory` | **1,542 MB** (S18: 1,880 MB) |
| One stored result | `bench.sh entry 5`, after a first search grew the scratch | **2 MB** (Wien, Basel, München; S16: 32 MB). The `Search stats (compact)` line logs 1.5–1.96 MB for the 20 full starts. On a fresh app the first `entry` reads 152 MB per result: that is the one ~444 MB scratch, kept for the next search |
| 4 concurrent 5-transfer searches, 4 permits | 4 streams at once (Stockholm, Bruxelles-Midi, København, Roma) | **OutOfMemoryError** in all four: 4 scratches of ~444 MB don't fit next to 1.54 GB. The streams then hang (B38). Target moved to S22 |
| The same 4 streams, 2 permits (default) | as above | All `done` in 8.7–13.2 s (2 of them queued), no OOM; live heap afterwards 2,334 MB (2 scratches, 4 results) |

## Compact search engine (S18, 2026-10-09)

The compact engine against the S16 baselines below, measured the same way with `--railradius.search.engine=compact` (warmer off, `-Xmx12g`, compact object headers). Results are byte-identical to the legacy engine (`SearchSnapshot`, gtfs-mini, dev and full), so the average station counts per transfer count match S16 exactly.

| Measure | How | Result |
|---|---|---|
| Startup | log `Started … in` | 57–58 s: the timetable store (14 s) is built next to the search timetables (18 s) |
| Idle live heap | `bench.sh memory` | 1,880 MB: S16 plus the 184 MB store |
| Held during a search | `bench.sh held`, 5 transfers | Stockholm on a fresh app: **646 MB** (legacy 896 MB). With a scratch that an earlier search already grew: 130 MB München, 133 MB Basel |
| Scratch per search | the `Search stats (compact)` log line | Up to ~445 MB on the largest searches (15–17 M stop arrivals): labels 274 MB, trip progress 118 MB. Kept for the next search, one per gate permit |

The gate of ≤ 200 MB per search is not met. Rounds 3–5 of a large search each make 5–6 M arrivals, and the next round boards from all of them; with up to 22 M boardings per search on top, the round structure the semantics contract fixes keeps the peak above ~300 MB even with smaller labels. See `decisions.md`.

Search time (`bench.sh times full`; the second run after riding started from the parallel remap, and after midnight, so its station counts are a day later):

| Transfers | Stream p50 | Stream p95 | S16 p95 | Share of S16 p95 |
|---|---|---|---|---|
| 0 | 7–8 ms | 26–27 ms | 38 ms | 70 % |
| 1 | 50–64 ms | 117–121 ms | 327 ms | 37 % |
| 2 | 183–246 ms | 565–571 ms | 1.2 s | 47 % |
| 3 | 625–755 ms | 1.43–1.47 s | 3.0 s | 48–49 % |
| 4 | 1.68–1.71 s | 2.91–3.02 s | 5.8 s | 50–52 % |
| 5 | 2.71–2.91 s | 4.14–4.50 s | 9.0 s | 46–50 % |

Output (the cached replay) is unchanged at ~100–130 ms for 4–5 transfers.

## Baselines (S16, 2026-10-09)

The numbers the later items of the compact search store (S17–S21) are measured against. Taken like the S13 baselines below, but with one String per station ID (S16) and `-XX:+UseCompactObjectHeaders`. Results are byte-identical to S13 (`SearchSnapshot`, dev and full).

| Measure | How | Result |
|---|---|---|
| Startup | log `Started … in` | 45–49 s: search timetables 19 s |
| Startup peak | `gc.log` (largest heap before a GC), `bench.sh memory` (peak working set) | heap 5.0 GB used, 5.4 GB committed; working set 5.1 GB |
| Idle live heap | `bench.sh memory` | **1,693–1,699 MB** (−39 % from 2,770; class histogram: 1,689 MB in 49.8 M objects) |
| Largest idle classes | `GC.class_histogram` | `Connection` 368 MB (11.5 M), `HashMap$Node` 302 MB, `Object[]` 162 MB, `byte[]` 155 MB, `int[]` 145 MB, `String` 113 MB (4.7 M), `HashMap$Node[]` 99 MB, `TripTimetable$Departure` 86 MB |
| Allocated per search | `bench.sh alloc` | 5 transfers: 5.4–6.3 GB Wien, 7.5–7.7 GB Bruxelles-Midi (S13: 4.9 GB, not explained); 3 transfers: 0.74 GB Brennero |
| Held during a search | `bench.sh held` | 5 transfers: 329 MB München, 610 MB Basel, 896 MB Stockholm. Sampled seconds apart, so it varies a lot between runs |
| One stored result | `bench.sh entry` on a fresh start | 5 transfers: **32 MB** (Paris, Zürich, Praha). After other searches the same command gave 2–27 MB: the live heap before it still held something of the earlier searches |

Search time per transfer count, measured as in S13:

| Transfers | Stream p50 | Stream p95 | Output p50 | Output p95 | Output share | Stations (avg) |
|---|---|---|---|---|---|---|
| 0 | 11 ms | 38 ms | 1 ms | 3 ms | 10 % | 244 |
| 1 | 87 ms | 327 ms | 9 ms | 38 ms | 13 % | 3,085 |
| 2 | 468 ms | 1.2 s | 50 ms | 76 ms | 9 % | 9,902 |
| 3 | 1.4 s | 3.0 s | 84 ms | 110 ms | 5 % | 16,663 |
| 4 | 3.6 s | 5.8 s | 108 ms | 128 ms | 3 % | 21,317 |
| 5 | 5.8 s | 9.0 s | 109 ms | 125 ms | 2 % | 24,476 |

## Baselines (S13, 2026-10-09)

The numbers before the compact search store; S16 replaces them as the reference. Full data as above, same machine, `-Xmx12g`, G1, no compact object headers, warmer off (`--railradius.cache.predictive-enabled=false`), one search at a time. Repeat with `scripts/bench.sh` (its header has the start command):

| Measure | How | Result |
|---|---|---|
| Startup | log `Started … in` | 48–49 s: reading the cache ~25 s, building the search timetables 21 s |
| Startup peak | `gc.log` (largest heap before a GC), `bench.sh memory` (peak working set) | heap 5.4 GB used, 5.9 GB committed; working set 5.9 GB |
| Idle live heap | `bench.sh memory` (`GC.run` + `GC.heap_info`) | **2,770 MB** (class histogram: 2,685 MB in 74.8 M objects) |
| Largest idle classes | `GC.class_histogram` | `byte[]` 659 MB, `Connection` 438 MB (11.5 M), `String` 393 MB (17.2 M), `HashMap$Node` 385 MB, `Object[]` 158 MB, `int[]` 147 MB, `TripTimetable$Departure` 123 MB |
| Allocated per search | `bench.sh alloc` (JFR `settings=profile`, thread allocation totals) | 5 transfers: 6.6 GB Wien, 4.9 GB Bruxelles-Midi; 3 transfers: 0.76 GB Brennero |
| Held during a search | `bench.sh held` (class histogram every ~2 s, peak minus before) | 5 transfers: 585 MB München, 707 MB Basel, 689 MB Stockholm. The samples are seconds apart, so the true peak can be higher |
| One stored result | `bench.sh entry` (live heap growth per raw cache entry) | 5 transfers: **29 MB** (average of Paris, Zürich, Praha) |
| Working set after searches | `bench.sh memory` after 7 searches | 9.6 GB: G1 grows the heap towards `-Xmx` |

Search time per transfer count (`bench.sh times full`: the 20 starts of `bench-stations.txt`, each 0 → 5 transfers, after a warm-up search). "Stream" is the time to the `done` event of a fresh search; it includes sending each round's stations. "Output" is the same stream again from the result cache, so only building the summaries and writing the SSE events:

| Transfers | Stream p50 | Stream p95 | Output p50 | Output p95 | Output share | Stations (avg) |
|---|---|---|---|---|---|---|
| 0 | 12 ms | 46 ms | 2 ms | 4 ms | 16 % | 244 |
| 1 | 93 ms | 436 ms | 11 ms | 35 ms | 13 % | 3,085 |
| 2 | 465 ms | 1.5 s | 50 ms | 102 ms | 12 % | 9,902 |
| 3 | 1.7 s | 5.2 s | 82 ms | 116 ms | 4 % | 16,663 |
| 4 | 4.0 s | 7.7 s | 107 ms | 137 ms | 3 % | 21,317 |
| 5 | 6.5 s | 10.3 s | 119 ms | 188 ms | 2 % | 24,476 |

Output share is the sum of output times over the sum of stream times. It stays far under 30 %, so the SSE output needs no separate work; the search is the cost.

## Parallel GTFS parse (#137, 2026-11-28)

Full data (49 zips), `-Xmx8g`, compact object headers, port 8081, no other big process, working set sampled every 2 s. The loader parses `railradius.gtfs.parse-threads` zips at once and applies them in file-name order. The store from both runs, built the same day, is byte-identical (`cmp`), and so it is on the dev feeds.

| | Sequential (`main` at 70b33dc) | 4 parse threads |
|---|---|---|
| Parsing the feeds | 406 s | 196 s |
| `gtfs_great-britain.zip` / `gtfs_germany.zip` | 149 s / 95 s | 186 s / 125 s (in parallel, slower each) |
| Merge, timetable store, writing the store | 98.5 s | 97 s |
| Whole load, start to store written | **504 s (8.4 min)** | **293 s (4.9 min)** |
| Peak working set | 4.2 GB | 4.8 GB (end of parsing) |

The parse is bounded by `gtfs_great-britain.zip`, so more threads gain little: with 4, the three next biggest feeds and all small ones finish while it runs. Each parsing feed holds its raw tables, so more threads raise the peak; 8 GB heap (`perf-check`'s `PARSE_HEAP`) leaves room. (With the loader of 2026-12-26 a whole load takes about 35 s, see below.)

## Track network (#110, 2026-11-28)

**Parallel PBF reader (#144, 2026-11-28).** The Europe extract built with the reader from before #143 (`70b33dc^1`) and with the parallel one (`70b33dc`), each jar run alone on the dev machine (12 threads, 16 GB), `-Xmx12g`, as `scripts/rail-tracks.sh europe` runs it; packaging not counted. Both files are byte-identical (`cmp`): 118,860,998 bytes, 12,812,755 points, 1,014,913 junctions, 1,258,374 chains.

| | Sequential (before #143) | Parallel (#143) |
|---|---|---|
| Build time | 13.7 min (824 s) | **7.4 min (441 s)** |
| Peak heap (GC log: before GC / live after GC) | 1.9 GB / 1.0 GB | 2.3 GB / 1.1 GB |
| Peak working set | 2.0 GB | 2.5 GB |

- The parallel reader keeps several inflated blocks in flight, so it peaks about 0.4 GB higher. `HEAP=12g` can stay: the heap never grew past 2.4 GB committed, so the limit costs nothing, and it leaves room for a larger extract.

**Rail-only extract (#142, 2026-11-29).** `scripts/rail-tracks.sh` now reads each extract's rail-only copy (`scripts/rail-extract.sh`, written by the tile build already). Reading the extracts: dev **1 s** instead of 16 s, Europe **12 s** instead of 7.3 min (439 s); packaging the backend not counted. Built from the full and from the rail-only extracts (Europe: the same `europe.osm.pbf` of 2026-11-27), `cmp` finds the files equal except bytes 9–40 (dev 8,751,175 and Europe 118,860,998 bytes): the header hash, which `TrackNetworkExtract` takes over the input files' names and sizes so the file names its downloads, and which nothing reads back. Every byte of the network is the same.

## Rail tiles (#93, 2026-11-27)

- **Tiles** (`data/rail-tiles/`): 4,157 tiles z4–z12, 172 of them merged from two countries; **0.73 MB** of tile bytes (5.2 MB on an NTFS disk, as each small file takes a cluster), **0.61 MB** gzipped as one archive. z4–z7: 23 tiles, 34 KB.
- **Inputs** (`data/osm-rail/`, kept for the next build): Geofabrik extracts 779 MB (Austria) + 316 MB (Hungary) + 334 MB (Slovakia), Planetiler jar 89 MB.
- **Build time:** 72 s with the extracts on disk (three Planetiler runs of ~10–25 s each plus JVM starts, the merge a few seconds); downloading the extracts adds their transfer time.
- **Europe (#98, 2026-11-28):** built from the Geofabrik Europe extract (35.6 GB; 54 min to download at ~10 MB/s) with `RAIL_TILES_WORK=E:/TMP/osm-rail scripts/rail-tiles.sh europe`. **Tiles:** 87,920 z3–z12 (main lines from z3 since 2026-11-28; z3: 7 tiles, 25 KB), bounds -32.7,29.6 to 46.8,81.5; **14.9 MB** of tile bytes (107 MB on an NTFS disk), **12.4 MB** gzipped as one archive. z4–z7: 452 tiles, 0.70 MB. **Build time** from the full extract (since #141 the build reads the rail-only copy, see below): **85.0 min** with the extract on disk (2026-11-29): Planetiler 79.5 min (node pass 15.0 min, way pass 64.0 min, tiles under a minute; slowed by paging, as its 46 GB of memory-mapped node locations far exceed the 16 GB of RAM), the rest the size in the script's last line (#166, below). Before #145 Planetiler wrote into the work dir and the script then moved the 88k files from E: to C:, 9 min of the 77–82 min measured on 2026-11-28; since #145 it writes them next to `data/rail-tiles/` and that move is gone. The tiles did not change (#146): built from the same `europe.osm.pbf` of 2026-11-27 with the script before #145 (`bcb070a^1`, Planetiler 78.0 min) and after it, `diff -r` finds no difference over the 89,990 files. **Disk:** the extract plus Planetiler's temp files (46 GB node locations, ~5 GB multipolygon cache, 2 GB features), so about **90 GB** free in the work dir; Planetiler asked for 41 GB and refused to start with 35 GB free. The temp files are deleted after the build, the extract is kept.
  - **Slow last line (#166, 2026-11-29):** the 5 min that the Europe build spent outside Planetiler were not the swap. `bash -x` prints a line only after its `$(…)` parts ran, so the `du -sh` in the script's summary line showed up as a gap after the `mv`; timed per step, the swap takes 0.1 s and deleting the old folder 1–22 s (dev or Europe). On Windows the first stat or open of each file that Java or Node just wrote waits a few ms (a fresh Node copy of the dev tiles: `du` 15 s at almost no CPU, then 0.3 s; the same copy made by Git Bash's `cp`: 0.3 s), so `du` over 88k fresh tiles took about 5 min. The script no longer prints the size. The wait moves to whatever opens the files first: a `diff -r` of the fresh Europe tiles took 8 min, and the first request for each tile served from the dev machine pays it once. Europe since: **50 s** in all (Planetiler 45 s, delete 1.1 s, swap 0.1 s, count 0.4 s); the tiles are identical (`diff -r` against the 2026-11-28 build from the full extract over 89,989 tiles, and against the dev tiles before #166).
