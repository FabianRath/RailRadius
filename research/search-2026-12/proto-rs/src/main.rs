// Prototype one-to-all profile search over the flat export (harness/FlatExport.java), for timing and accuracy
// experiments. A simplified copy of the server's round search: all start departures at once, per-event pruning by
// duration and days, transfer sweep with a 0..180 min window, 63-bit week-period day masks. Results: fastest
// minutes per station per transfer count. ProtoSearch.java is the same algorithm line for line in Java.
use std::fs;
use std::io::Write;
use std::time::Instant;

pub const MAX_WAIT: i32 = 180 * 60;
pub const MIN_WAIT: i32 = 0;
pub const DAY: i32 = 86400;
pub const NO_LEG: i32 = -1;
pub const ROUNDS: usize = 6;
const PERIODS: u32 = 9;
const ALL: u64 = (1u64 << 63) - 1;
// arrival sort key: station (16 bits) | time + DAY (18 bits) | arrival index (28 bits)
const IDX_BITS: u32 = 28;
const T_BITS: u32 = 18;

fn sundays() -> u64 {
    (0..PERIODS).fold(0u64, |m, p| m | 1u64 << (p * 7 + 6))
}
fn mondays() -> u64 {
    (0..PERIODS).fold(0u64, |m, p| m | 1u64 << (p * 7))
}
// FL28 files (one bit per day of a 4-week horizon) have no Sundays or Mondays to wrap: a day later is m << 1
const MAGIC_DAYS28: i32 = 0x464c3238;
const ALL28: u64 = (1u64 << 28) - 1;
fn fwd(m: u64, sun: u64, all: u64) -> u64 {
    let s = m & sun;
    (((m & !sun) << 1) | (s >> 6) | (s << 1)) & all
}
fn back(m: u64, mon: u64) -> u64 {
    let x = m & mon;
    ((m & !mon) >> 1) | (x << 6) | (x >> 1)
}
// GtfsTime.diffMinutes in seconds, at least 0: a difference below -60 min wraps by a day
fn clamp_diff(from: i32, to: i32) -> i32 {
    let m = (to - from) / 60;
    let m = if m < -60 { m + 1440 } else { m };
    m.max(0) * 60
}

pub struct Data {
    pub days28: bool,
    pub ns: usize,
    pub nt: usize,
    pub tfe: Vec<u32>,
    pub ev_st: Vec<u32>,
    pub dep: Vec<i32>,
    pub arr: Vec<i32>,
    pub leave: Vec<u8>,
    pub tmask: Vec<u64>,
    pub ev_trip: Vec<u32>,
    // departures per station, by normalized time: (time mod day, event)
    pub dstart: Vec<u32>,
    pub dtime: Vec<i32>,
    pub devent: Vec<u32>,
}

fn rd_i32(b: &[u8], off: &mut usize, n: usize) -> Vec<i32> {
    let v = b[*off..*off + 4 * n]
        .chunks_exact(4)
        .map(|c| i32::from_le_bytes([c[0], c[1], c[2], c[3]]))
        .collect();
    *off += 4 * n;
    v
}

impl Data {
    pub fn from_bytes(b: &[u8], min_days: u32) -> Data {
        let mut off = 0;
        let h = rd_i32(b, &mut off, 4);
        let (ns, nt, ne) = (h[1] as usize, h[2] as usize, h[3] as usize);
        let days28 = h[0] == MAGIC_DAYS28;
        let tfe: Vec<u32> = rd_i32(b, &mut off, nt + 1).into_iter().map(|x| x as u32).collect();
        let ev_st: Vec<u32> = rd_i32(b, &mut off, ne).into_iter().map(|x| x as u32).collect();
        let dep = rd_i32(b, &mut off, ne);
        let arr = rd_i32(b, &mut off, ne);
        let leave = b[off..off + ne].to_vec();
        off += ne;
        let mut tmask: Vec<u64> =
            b[off..off + 8 * nt].chunks_exact(8).map(|c| u64::from_le_bytes(c.try_into().unwrap())).collect();
        if std::env::var("PROTO_WEEKDAYS").is_ok() {
            // lossy: a trip runs on its weekdays in every period, so trains of different periods connect
            for m in tmask.iter_mut() {
                let wd = (0..PERIODS).fold(0u64, |w, p| w | (*m >> (p * 7)) & 0x7f);
                *m = (0..PERIODS).fold(0u64, |w, p| w | wd << (p * 7));
            }
        }
        if let Ok(n) = std::env::var("PROTO_PERIODS") {
            // lossy: only the first n six-week periods from today; trips running only later are dropped
            let keep = (1u64 << (7 * n.parse::<u32>().unwrap())) - 1;
            for m in tmask.iter_mut() {
                *m &= keep;
            }
        }
        if std::env::var("PROTO_NODAYS").is_ok() {
            // lossy: every trip that runs at all runs every day
            for m in tmask.iter_mut() {
                if *m != 0 {
                    *m = if days28 { ALL28 } else { ALL };
                }
            }
        }
        if min_days > 0 {
            for m in tmask.iter_mut() {
                if m.count_ones() < min_days {
                    *m = 0;
                }
            }
        }
        let (tfe, ev_st, dep, arr, leave, tmask) = if std::env::var("PROTO_REORDER").is_ok() {
            reorder(&tfe, &ev_st, &dep, &arr, &leave, &tmask)
        } else {
            (tfe, ev_st, dep, arr, leave, tmask)
        };
        let mut ev_trip = vec![0u32; ne];
        for t in 0..nt {
            for e in tfe[t]..tfe[t + 1] {
                ev_trip[e as usize] = t as u32;
            }
        }
        let ok = |e: usize| dep[e] != NO_LEG && leave[e] != 0 && tmask[ev_trip[e] as usize] != 0;
        let mut cnt = vec![0u32; ns + 1];
        for e in 0..ne {
            if ok(e) {
                cnt[ev_st[e] as usize + 1] += 1;
            }
        }
        for s in 0..ns {
            cnt[s + 1] += cnt[s];
        }
        let dstart = cnt.clone();
        let mut fill = cnt;
        let tot = dstart[ns] as usize;
        let mut key = vec![0u64; tot];
        for e in 0..ne {
            if ok(e) {
                let s = ev_st[e] as usize;
                key[fill[s] as usize] = (dep[e].rem_euclid(DAY) as u64) << 32 | e as u64;
                fill[s] += 1;
            }
        }
        for s in 0..ns {
            key[dstart[s] as usize..dstart[s + 1] as usize].sort_unstable();
        }
        let dtime = key.iter().map(|k| (k >> 32) as i32).collect();
        let devent = key.iter().map(|k| *k as u32).collect();
        Data { days28, ns, nt, tfe, ev_st, dep, arr, leave, tmask, ev_trip, dstart, dtime, devent }
    }
}


// Exact, data layout only: trips renumbered by their station sequence, then first departure, so the trips of a line
// lie next to each other in memory.
#[allow(clippy::type_complexity)]
fn reorder(tfe: &[u32], ev_st: &[u32], dep: &[i32], arr: &[i32], leave: &[u8], tmask: &[u64])
           -> (Vec<u32>, Vec<u32>, Vec<i32>, Vec<i32>, Vec<u8>, Vec<u64>) {
    let nt = tfe.len() - 1;
    let mut order: Vec<usize> = (0..nt).collect();
    order.sort_by(|&a, &b| {
        let sa = &ev_st[tfe[a] as usize..tfe[a + 1] as usize];
        let sb = &ev_st[tfe[b] as usize..tfe[b + 1] as usize];
        sa.cmp(sb).then(dep[tfe[a] as usize].cmp(&dep[tfe[b] as usize]))
    });
    let (mut ntfe, mut nst, mut ndep, mut narr, mut nleave, mut nmask) =
        (vec![0u32], Vec::new(), Vec::new(), Vec::new(), Vec::new(), Vec::new());
    for &t in &order {
        let r = tfe[t] as usize..tfe[t + 1] as usize;
        nst.extend_from_slice(&ev_st[r.clone()]);
        ndep.extend_from_slice(&dep[r.clone()]);
        narr.extend_from_slice(&arr[r.clone()]);
        nleave.extend_from_slice(&leave[r]);
        nmask.push(tmask[t]);
        ntfe.push(nst.len() as u32);
    }
    (ntfe, nst, ndep, narr, nleave, nmask)
}

// Arrivals of a round as parallel arrays
#[derive(Default)]
struct Arrs {
    st: Vec<u32>,
    t: Vec<i32>,
    d: Vec<i32>,
    mask: Vec<u64>,
}
impl Arrs {
    fn clear(&mut self) {
        self.st.clear();
        self.t.clear();
        self.d.clear();
        self.mask.clear();
    }
    fn push(&mut self, st: u32, t: i32, d: i32, mask: u64) {
        self.st.push(st);
        self.t.push(t);
        self.d.push(d);
        self.mask.push(mask);
    }
}

pub struct Scratch {
    best: Vec<i32>,
    best_mask: Vec<u64>,
    narrow: bool,
    reached: Vec<u64>,
    touched: Vec<u32>,
    pub res: Vec<[i32; ROUNDS]>,
    pub res_touched: Vec<u32>,
    cur: Arrs,
    next: Arrs,
    keys: Vec<u64>,
    // transfer window: arrival indexes
    win: Vec<u32>,
    pub stats_rides: u64,
    pub stats_arrs: u64,
    pub ns_sort: u64,
    pub ns_transfer: u64,
}

impl Scratch {
    pub fn new(d: &Data) -> Scratch {
        Scratch {
            best: vec![i32::MAX; d.dep.len()],
            best_mask: vec![0; d.dep.len()],
            narrow: std::env::var("PROTO_NARROW").is_ok(),
            reached: vec![0; d.dep.len()],
            touched: Vec::new(),
            res: vec![[i32::MAX; ROUNDS]; d.ns],
            res_touched: Vec::new(),
            cur: Arrs::default(),
            next: Arrs::default(),
            keys: Vec::new(),
            win: Vec::new(),
            stats_rides: 0,
            stats_arrs: 0,
            ns_sort: 0,
            ns_transfer: 0,
        }
    }
    fn reset(&mut self) {
        for &e in &self.touched {
            self.best[e as usize] = i32::MAX;
            self.best_mask[e as usize] = 0;
            self.reached[e as usize] = 0;
        }
        self.touched.clear();
        for &s in &self.res_touched {
            self.res[s as usize] = [i32::MAX; ROUNDS];
        }
        self.res_touched.clear();
        self.stats_rides = 0;
        self.stats_arrs = 0;
        self.ns_sort = 0;
        self.ns_transfer = 0;
    }
}

pub struct Opts {
    pub tol: i32,
    pub max_t: usize,
    pub win_from: i32,
    pub win_to: i32,
}

struct Masks {
    sun: u64,
    mon: u64,
    all: u64,
}

// Rides the trip of event e from there: journey seconds d0 at its departure, days mask in the trip's frame.
fn ride(d: &Data, sc: &mut Scratch, m: &Masks, start: u32, e: usize, d0: i32, mask: u64, k: usize, tol: i32) {
    let mut mask = mask;
    // exact: on the days of a ride of this trip at least as fast here, that ride is ahead for the rest of the trip
    if sc.narrow && d0 >= sc.best[e] {
        mask &= !sc.best_mask[e];
        if mask == 0 {
            return;
        }
    }
    if d0 + tol >= sc.best[e] && mask & !sc.reached[e] == 0 {
        return;
    }
    if sc.best[e] == i32::MAX {
        sc.touched.push(e as u32);
    }
    if d0 < sc.best[e] {
        sc.best[e] = d0;
        sc.best_mask[e] = mask;
    }
    sc.reached[e] |= mask;
    sc.stats_rides += 1;
    let end = d.tfe[d.ev_trip[e] as usize + 1] as usize;
    let dep0 = d.dep[e];
    let mut dur = d0;
    let mut j = e + 1;
    while j < end {
        if d.arr[j] == NO_LEG {
            break;
        }
        dur += clamp_diff(d.dep[j - 1], d.arr[j]);
        if sc.narrow && dur >= sc.best[j] {
            mask &= !sc.best_mask[j];
            if mask == 0 {
                break;
            }
        }
        if dur + tol >= sc.best[j] && mask & !sc.reached[j] == 0 {
            break;
        }
        if sc.best[j] == i32::MAX {
            sc.touched.push(j as u32);
        }
        if dur < sc.best[j] {
            sc.best[j] = dur;
            sc.best_mask[j] = mask;
        }
        sc.reached[j] |= mask;
        let st = d.ev_st[j];
        if st != start {
            let a = dep0 + (dur - d0);
            let mut cm = mask;
            for _ in 0..a.div_euclid(DAY) {
                cm = fwd(cm, m.sun, m.all);
            }
            sc.next.push(st, a.rem_euclid(DAY), dur, cm);
            let r = &mut sc.res[st as usize];
            if r.iter().all(|&x| x == i32::MAX) {
                sc.res_touched.push(st);
            }
            if dur < r[k] {
                r[k] = dur;
            }
        }
        if d.dep[j] == NO_LEG || d.leave[j] == 0 {
            break;
        }
        dur += clamp_diff(d.arr[j], d.dep[j]);
        j += 1;
    }
}

// Nanoseconds for the sweep statistics; 0 in WebAssembly, where Instant::now panics without a host clock
#[cfg(not(target_arch = "wasm32"))]
fn now_ns() -> u64 {
    use std::sync::OnceLock;
    static T0: OnceLock<Instant> = OnceLock::new();
    T0.get_or_init(Instant::now).elapsed().as_nanos() as u64
}
#[cfg(target_arch = "wasm32")]
fn now_ns() -> u64 {
    0
}

pub fn search(d: &Data, sc: &mut Scratch, start: u32, o: &Opts) {
    sc.reset();
    let m = if d.days28 { Masks { sun: 0, mon: 0, all: ALL28 } } else { Masks { sun: sundays(), mon: mondays(), all: ALL } };
    sc.next.clear();
    let s = start as usize;
    for p in d.dstart[s] as usize..d.dstart[s + 1] as usize {
        let tn = d.dtime[p];
        if tn < o.win_from || tn >= o.win_to {
            continue;
        }
        let e = d.devent[p] as usize;
        ride(d, sc, &m, start, e, 0, d.tmask[d.ev_trip[e] as usize], 0, o.tol);
    }
    for k in 1..=o.max_t {
        std::mem::swap(&mut sc.cur, &mut sc.next);
        sc.next.clear();
        sc.stats_arrs += sc.cur.st.len() as u64;
        // overnight copies: an arrival late in the day can catch a departure after midnight, a day later
        let n = sc.cur.st.len();
        for i in 0..n {
            if sc.cur.t[i] >= DAY - MAX_WAIT {
                let (st, t, dd, mk) = (sc.cur.st[i], sc.cur.t[i], sc.cur.d[i], sc.cur.mask[i]);
                sc.cur.push(st, t - DAY, dd, fwd(mk, m.sun, m.all));
            }
        }
        let mut keys = std::mem::take(&mut sc.keys);
        keys.clear();
        for i in 0..sc.cur.st.len() {
            keys.push((sc.cur.st[i] as u64) << (T_BITS + IDX_BITS) | ((sc.cur.t[i] + DAY) as u64) << IDX_BITS | i as u64);
        }
        let ts = now_ns();
        keys.sort_unstable();
        sc.ns_sort += now_ns() - ts;
        let ts = now_ns();
        let mut i = 0;
        while i < keys.len() {
            let st = keys[i] >> (T_BITS + IDX_BITS);
            let mut z = i;
            while z < keys.len() && keys[z] >> (T_BITS + IDX_BITS) == st {
                z += 1;
            }
            transfer(d, sc, &m, start, &keys[i..z], st as usize, k, o.tol);
            i = z;
        }
        sc.ns_transfer += now_ns() - ts;
        sc.keys = keys;
    }
}

fn transfer(d: &Data, sc: &mut Scratch, m: &Masks, start: u32, group: &[u64], s: usize, k: usize, tol: i32) {
    let (a0, a1) = (d.dstart[s] as usize, d.dstart[s + 1] as usize);
    if a0 == a1 {
        return;
    }
    let idx_mask = (1u64 << IDX_BITS) - 1;
    let mut win = std::mem::take(&mut sc.win);
    win.clear();
    let mut hi = 0;
    for p in a0..a1 {
        let dt = d.dtime[p];
        while hi < group.len() && sc.cur.t[(group[hi] & idx_mask) as usize] <= dt - MIN_WAIT {
            let a = (group[hi] & idx_mask) as usize;
            // a stays in the window longest and starts latest: drop members it beats on all their days
            let sa = sc.cur.t[a] - sc.cur.d[a];
            let ma = sc.cur.mask[a];
            let cur = &sc.cur;
            win.retain(|&w| {
                let w = w as usize;
                !(cur.t[w] - cur.d[w] <= sa + tol && cur.mask[w] & !ma == 0)
            });
            win.push(a as u32);
            hi += 1;
        }
        let cur = &sc.cur;
        win.retain(|&w| cur.t[w as usize] >= dt - MAX_WAIT);
        if win.is_empty() {
            continue;
        }
        let e = d.devent[p] as usize;
        let t = d.ev_trip[e] as usize;
        let off = d.dep[e].div_euclid(DAY);
        let mut cal = d.tmask[t];
        for _ in 0..off {
            cal = fwd(cal, m.sun, m.all);
        }
        let mut covered = 0u64;
        loop {
            let mut bi = usize::MAX;
            let mut bs = i32::MIN;
            for &w in win.iter() {
                let w = w as usize;
                let sw = sc.cur.t[w] - sc.cur.d[w];
                if sc.cur.mask[w] & cal & !covered != 0 && sw > bs {
                    bs = sw;
                    bi = w;
                }
            }
            if bi == usize::MAX {
                break;
            }
            let bm = sc.cur.mask[bi] & cal & !covered;
            covered |= bm;
            let mut tm = bm;
            for _ in 0..off {
                tm = back(tm, m.mon);
            }
            tm &= d.tmask[t];
            if tm != 0 {
                let d0 = sc.cur.d[bi] + (dt - sc.cur.t[bi]);
                ride(d, sc, m, start, e, d0, tm, k, tol);
            }
        }
    }
    sc.win = win;
}


// Lossy upper bound: which stations k changes reach if every train connects with every other at a shared station,
// whatever the time and days. Each trip is ridden from the earliest stop any round boarded it at (like trip-based
// routing). Writes res[station][k] = 0 for the fewest k.
pub fn static_search(d: &Data, sc: &mut Scratch, first_board: &mut Vec<u32>, start: u32, max_t: usize) {
    sc.reset();
    first_board.iter_mut().for_each(|x| *x = u32::MAX);
    let mut frontier: Vec<u32> = vec![start];
    let mut next: Vec<u32> = Vec::new();
    for k in 0..=max_t {
        next.clear();
        for &s in &frontier {
            let s = s as usize;
            for p in d.dstart[s] as usize..d.dstart[s + 1] as usize {
                let e = d.devent[p] as usize;
                let t = d.ev_trip[e] as usize;
                let stop = first_board[t].min(d.tfe[t + 1]) as usize;
                if e >= stop {
                    continue;
                }
                first_board[t] = e as u32;
                let mut j = e + 1;
                while j < stop {
                    if d.arr[j] == NO_LEG {
                        break;
                    }
                    let st = d.ev_st[j];
                    let r = &mut sc.res[st as usize];
                    if st != start && r.iter().all(|&x| x == i32::MAX) {
                        sc.res_touched.push(st);
                        r[k] = 0;
                        next.push(st);
                    }
                    if d.dep[j] == NO_LEG || d.leave[j] == 0 {
                        break;
                    }
                    j += 1;
                }
            }
        }
        std::mem::swap(&mut frontier, &mut next);
    }
}

pub fn result_lines(sc: &Scratch, ids: &[String]) -> Vec<String> {
    let mut rows: Vec<String> = Vec::new();
    for &st in &sc.res_touched {
        let r = sc.res[st as usize];
        let mut line = ids[st as usize].clone();
        let mut prev = i32::MAX;
        for k in 0..ROUNDS {
            if r[k] < prev {
                line.push_str(&format!(" {}:{}", k, r[k] / 60));
                prev = r[k];
            }
        }
        rows.push(line);
    }
    rows.sort();
    rows
}

#[cfg(not(target_arch = "wasm32"))]
fn main() {
    let args: Vec<String> = std::env::args().collect();
    // proto <dir> <startsFile> <outFile|-> <reps> [maxT] [winFromH winToH] [minDays]
    let dir = &args[1];
    let reps: usize = args[4].parse().unwrap();
    let max_t: usize = args.get(5).map(|x| x.parse().unwrap()).unwrap_or(5);
    let win_from = args.get(6).map(|x| (x.parse::<f64>().unwrap() * 3600.0) as i32).unwrap_or(-DAY);
    let win_to = args.get(7).map(|x| (x.parse::<f64>().unwrap() * 3600.0) as i32).unwrap_or(2 * DAY);
    let min_days: u32 = args.get(8).map(|x| x.parse().unwrap()).unwrap_or(0);
    let t0 = Instant::now();
    let d = Data::from_bytes(&fs::read(format!("{}/flat.bin", dir)).expect("read flat.bin"), min_days);
    let ids: Vec<String> =
        fs::read_to_string(format!("{}/stations.txt", dir)).unwrap().lines().map(String::from).collect();
    let by_id: std::collections::HashMap<&str, u32> =
        ids.iter().enumerate().map(|(i, s)| (s.as_str(), i as u32)).collect();
    eprintln!("load ms {} stations {} trips {} events {}", t0.elapsed().as_millis(), d.ns, d.nt, d.dep.len());
    let starts: Vec<String> =
        fs::read_to_string(&args[2]).unwrap().lines().filter(|l| !l.is_empty()).map(String::from).collect();
    let mut sc = Scratch::new(&d);
    let tol = std::env::var("PROTO_TOL_MIN").map(|v| v.parse::<i32>().unwrap() * 60).unwrap_or(0);
    let o = Opts { tol, max_t, win_from, win_to };
    let mut out: Option<Box<dyn Write>> = if args[3] == "-" {
        None
    } else {
        Some(Box::new(std::io::BufWriter::new(fs::File::create(&args[3]).unwrap())))
    };
    let static_mode = std::env::var("PROTO_STATIC").is_ok();
    let mut first_board = vec![u32::MAX; d.nt];
    let mut best = vec![f64::MAX; starts.len()];
    for r in 0..reps {
        for (i, sid) in starts.iter().enumerate() {
            let s = by_id[sid.as_str()];
            let t = Instant::now();
            if static_mode {
                static_search(&d, &mut sc, &mut first_board, s, max_t);
            } else {
                search(&d, &mut sc, s, &o);
            }
            let ms = t.elapsed().as_secs_f64() * 1000.0;
            best[i] = best[i].min(ms);
            if r == 0 {
                if let Some(w) = out.as_mut() {
                    writeln!(w, "## {}", sid).unwrap();
                    for line in result_lines(&sc, &ids) {
                        writeln!(w, "{}", line).unwrap();
                    }
                }
                eprintln!("{} ms {:.1} rides {} arrs {} stations {} sort ms {} transfer ms {}", sid, ms, sc.stats_rides, sc.stats_arrs,
                          sc.res_touched.len(), sc.ns_sort / 1_000_000, sc.ns_transfer / 1_000_000);
            }
        }
    }
    let mut b = best.clone();
    b.sort_by(|x, y| x.partial_cmp(y).unwrap());
    let sum: f64 = b.iter().sum();
    println!("p50 {:.1} p95 {:.1} sum {:.1}", b[b.len() / 2], b[((b.len() as f64 * 0.95).ceil() as usize).max(1) - 1],
             sum);
}
