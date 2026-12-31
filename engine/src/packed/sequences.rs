//! The distinct stop sequences, and where each new station is. Most are variants of others: cut short, begun later, a
//! stop skipped, the way back. So each stop is chosen among those next to the one before so far, by how often each
//! was, by what followed the last stops in the sequence most like this one either way round, and by the direction.
//!
//! The sequences come feed by feed, and within a feed all that begin at one station together, the stations in the order
//! the feed's sequences reach them (`Timetable::sequence_order`).
use super::SEQUENCE_KINDS;
use super::choice::{Choice, HASHED};
use super::coder::{Bits, Model};
use super::timetable::Timetable;
use crate::search::lists::MAX_STOPS;
use super::places::{Places, Way};
use super::table::Table;

const COUNT: usize = SEQUENCE_KINDS;
const BEGIN: usize = SEQUENCE_KINDS + 1;
const RANK: usize = SEQUENCE_KINDS + 5;

const TRAITS: usize = 13;
const LIKE_STOPS: usize = 3;
const FEW: usize = 10;
const FAR_CANDIDATES: usize = 300;
// Answers that are no known station; END also stands between sequences
const END: u32 = u32::MAX;
const NEW: u32 = u32::MAX - 1;
const OTHER: u32 = u32::MAX - 2;

/// A station next to another one in some sequence.
#[derive(Clone, Copy)]
struct Next {
    to: u32,
    times: u16,
    back: u16, // how often the other way round
    used: u32, // the last sequence with it, either way
}

/// The sequence so far like one before, followed in one direction.
#[derive(Default, Clone, Copy)]
struct Like {
    at: usize, // the place in the flat list of the stop that comes next; 0: none
    length: u32,
}

/// What the sequences told so far say.
#[derive(Default)]
struct Told {
    places: Places,
    next: Vec<Vec<Next>>, // by station
    begun: Vec<u32>, // how many sequences begin at each
    ended: Vec<u32>,
    met: Vec<u32>, // and stop there
    placed: Vec<[(u32, u32); 2]>, // the last two sequences with it, and where in them
    visited: Vec<u32>, // the last sequence that stopped there so far
    flat: Vec<u32>, // all sequences, END before, between and after them
    after: Table, // the place after the last time these stops came in this order
    before: Table, // the place before the last time they came the other way round, and 1 more
    triples: Table, // how often three stops followed each other, END counting as one
    whole: Table, // the sequences as a whole
    traits: Vec<u16>,
    marks: Vec<u32>, // the last look around that came to the station
    looks: u32,
}

fn log(number: u32) -> u32 {
    u32::BITS - number.leading_zeros()
}

#[inline(always)]
fn key(count: usize, stop: impl Fn(usize) -> u32) -> u64 {
    (0..count).fold(count as u64, |hash, i| {
        let mixed = (hash ^ u64::from(stop(i))).wrapping_mul(0x9E37_79B9_7F4A_7C15);
        mixed ^ mixed >> 31
    }) | 1
}

fn triple(a: u32, b: u32, c: u32) -> u64 {
    key(3, |i| [a, b, c][i])
}

/// How far, in steps of 1.6 times.
fn ring(metres: f64) -> u32 {
    let (mut ring, mut end) = (0, 800.0);
    while metres > end && ring < 14 { end *= 1.6; ring += 1; }
    ring
}

/// In which direction the one way goes on after the other, and how far.
fn turn(from: &Option<Way>, to: &Option<Way>) -> u32 {
    match (from, to) {
        (Some(a), Some(b)) => (
            (a.x * b.x + a.y * b.y) / (a.length * b.length + 1.0) * 3.99 + 4.0
        ) as u32 | ring(b.length) << 3,
        (None, Some(b)) => ring(b.length) << 3 | 1 << 7,
        _ => 1 << 8,
    }
}

impl Told {
    /// Adds what follows from the sequence as a whole.
    fn learn(&mut self, number: u32, sequence: &[u32]) {
        if self.flat.is_empty() { self.flat.push(END); }
        let from = self.flat.len();
        self.flat.extend(sequence);
        self.flat.push(END);
        let end = self.flat.len();
        for at in from..end - 1 {
            for stops in 1..=LIKE_STOPS {
                // Followed by at + 1; the other way round these stops come from at + stops - 1 down, then at - 1
                if at + 1 >= from + stops {
                    *self.after.entry(key(stops, |i| self.flat[at + 1 - stops + i])) = at as u32 + 1;
                }
                if at + stops < end { *self.before.entry(key(stops, |i| self.flat[at + stops - 1 - i])) = at as u32; }
            }
        }
        for at in from - 1..end - 2 {
            *self.triples.entry(triple(self.flat[at], self.flat[at + 1], self.flat[at + 2])) += 1;
        }
        *self.whole.entry(key(sequence.len(), |i| sequence[i])) = 1;
        self.begun[sequence[0] as usize] += 1;
        self.ended[sequence[sequence.len() - 1] as usize] += 1;
        for legs in sequence.windows(2) {
            for (from, to, forth) in [(legs[0], legs[1], 1), (legs[1], legs[0], 0)] {
                let known = &mut self.next[from as usize];
                let place = known.iter().position(|next| next.to == to).unwrap_or_else(
                    || { known.push(Next { to, times: 0, back: 0, used: 0 }); known.len() - 1 }
                );
                known[place].times = known[place].times.saturating_add(forth);
                known[place].back = known[place].back.saturating_add(1 - forth);
                known[place].used = number;
            }
        }
        for (stop, &station) in sequence.iter().enumerate() {
            let at = &mut self.placed[station as usize];
            if at[0].0 != number { at[1] = at[0]; }
            at[0] = (number, stop as u32);
        }
    }

    /// Goes on after the stop, or looks for another sequence with the last stops.
    fn follow(&self, like: Like, told: &[u32], back: bool) -> Like {
        if like.length > 0 && self.flat[like.at] == told[told.len() - 1] {
            return Like { at: if back { like.at - 1 } else { like.at + 1 }, length: like.length + 1 };
        }
        for stops in (1..=LIKE_STOPS.min(told.len())).rev() {
            let stops_key = key(stops, |i| told[told.len() - stops + i]);
            let at = if back { self.before.get(stops_key) } else { self.after.get(stops_key) };
            if at != 0 { return Like { at: at as usize - usize::from(back), length: stops as u32 }; }
        }
        Like::default()
    }

    fn says(&self, like: Like) -> u32 {
        if like.length == 0 { OTHER } else { self.flat[like.at] }
    }

    /// Where the station is seen from the other one in the last sequences with that.
    fn relation(&self, from: u32, to: u32, which: usize) -> u32 {
        let (own, other) = (self.placed[from as usize][which], self.placed[to as usize][which]);
        if own.0 == END { return 0; }
        if other.0 != own.0 { return 1; }
        match other.1 as i32 - own.1 as i32 { 1 => 2, -1 => 3, d if d > 1 => 4, d if d < -1 => 5, _ => 6 }
    }

    /// The traits of each candidate for the stop after those told.
    fn weigh(&mut self, i: usize, told: &[u32], candidates: &[u32], likes: [Like; 2], new_before: u32) {
        let before = told[told.len() - 1];
        let second = if told.len() > 1 { told[told.len() - 2] } else { END };
        let says = likes.map(|like| self.says(like));
        let lengths = likes.map(|like| like.length.min(12));
        let agree = u32::from(says[0] == says[1]);
        let whole = self.whole.get(key(told.len(), |i| told[i]));
        let from = if second != END { self.places.way(second, before) } else { None };
        let known = &self.next[before as usize];
        let around = log(known.len() as u32);
        let total = log(self.met[before as usize]).min(12);
        self.traits.clear();
        for &candidate in candidates {
            let special = candidate >= OTHER;
            let kind = if special { END - candidate + 1 } else { 0 };
            let (mut times, mut back, mut used) = (0, 0, 0);
            if candidate == END {
                (times, back) = (self.ended[before as usize], self.begun[before as usize]);
            } else if !special {
                if let Some(edge) = known.iter().find(|next| next.to == candidate) {
                    (times, back, used) = (edge.times.into(), edge.back.into(), i as u32 - edge.used);
                }
            }
            let (times, back) = (log(times).min(9), log(back).min(9));
            let forth = log(self.triples.get(triple(second, before, candidate))).min(7);
            let reverse = log(self.triples.get(triple(candidate, before, second))).min(7);
            let hits = [u32::from(says[0] == candidate) * lengths[0], u32::from(says[1] == candidate) * lengths[1]];
            let relations =
                if candidate == END { 7 } else if special { 6 } else { self.relation(before, candidate, 0) };
            let relations = relations | if special { 0 } else { self.relation(before, candidate, 1) << 3 };
            let way = if special { 1 << 9 } else { turn(&from, &self.places.way(before, candidate)) };
            let visited = u32::from(!special && self.visited[candidate as usize] == i as u32);
            self.traits.extend([
                kind | times << 2 | back << 6 | total << 10,
                forth | reverse << 3 | kind << 6 | agree << 8,
                hits[0] | lengths[1] << 4 | agree << 8 | kind << 9,
                hits[1] | lengths[0] << 4 | agree << 8 | kind << 9,
                hits[0] | hits[1] << 4 | kind << 8,
                relations | kind << 6,
                relations & 7 | hits[0].min(4) << 3 | hits[1].min(4) << 6 | kind << 9,
                way | kind << 10,
                visited | kind << 1 | (told.len().min(31) as u32) << 3,
                log(used).min(15) | times.min(3) << 4 | kind << 6,
                kind | whole << 2 | (new_before & 15) << 3 | around.min(7) << 7,
                context!(second, before, candidate) >> HASHED,
                context!(before, candidate) >> HASHED,
            ].map(|number| number as u16));
        }
    }

    /// Known stations that were never next to the last stop: of the sequences before, and some stops on.
    fn far(&mut self, i: usize, told: &[u32], sequences: &[Vec<u32>]) -> Vec<u32> {
        let before = told[told.len() - 1];
        self.looks += 1;
        let look = self.looks;
        let marks = &mut self.marks;
        let known = &self.next[before as usize];
        marks[before as usize] = look;
        for next in known { marks[next.to as usize] = look; }
        let mut candidates: Vec<(u32, u32)> = Vec::new();
        let mut add = |candidates: &mut Vec<(u32, u32)>, station: u32, hop: u32| {
            if candidates.len() < FAR_CANDIDATES && std::mem::replace(&mut marks[station as usize], look) != look {
                candidates.push((station, hop));
            }
        };
        for (back, sequence) in sequences.iter().rev().take(3).enumerate() {
            for &station in sequence { add(&mut candidates, station, back as u32); }
        }
        for near in known { for far in &self.next[near.to as usize] { add(&mut candidates, far.to, 4); } }
        for place in 0..candidates.len() {
            for far in &self.next[candidates[place].0 as usize] { add(&mut candidates, far.to, 5); }
        }
        let from = if told.len() > 1 { self.places.way(told[told.len() - 2], before) } else { None };
        self.traits.clear();
        for &(station, hop) in &candidates {
            let relations = self.relation(before, station, 0) | self.relation(before, station, 1) << 3;
            let way = turn(&from, &self.places.way(before, station));
            let met = log(self.met[station as usize]);
            let visited = u32::from(self.visited[station as usize] == i as u32);
            let neighbours = log(self.next[station as usize].len() as u32);
            let traits = [
                hop,
                hop | relations << 3,
                way >> 3 | hop << 7,
                way,
                way & 7 | hop << 4,
                met | hop << 5,
                neighbours | hop << 4,
                visited | hop << 1,
                relations & 7 | (way & 7) << 3,
                station & 0x3fff,
                met | (way >> 3) << 5,
                0,
                0,
            ];
            self.traits.extend(traits.map(|number| number as u16));
        }
        self.traits.extend([0x3e00; TRAITS]);
        candidates.into_iter().map(|(station, _)| station).collect()
    }

    /// What tells whether more sequences begin at the station; here: how many did just now.
    fn begin_contexts(&self, station: u32, here: u32, i: usize) -> [u32; 7] {
        let s = station as usize;
        let (ends, meets, around) = (log(self.ended[s]), log(self.met[s]), self.next[s].len() as u32);
        let old = log(i as u32 - self.placed[s][0].0);
        let few = here.min(3);
        [
            context!(here, ends),
            context!(here.min(7), ends, meets),
            context!(here, around.min(12)),
            context!(few, ends, around.min(6), old.min(8)),
            context!(few, log(self.begun[s]), ends),
            context!(here, meets.min(8), around.min(6)),
            context!(here.min(20), self.ended[s].min(20)),
        ]
    }

    fn add_station(&mut self) -> u32 {
        self.next.push(Vec::new());
        self.begun.push(0);
        self.ended.push(0);
        self.met.push(0);
        self.visited.push(END);
        self.marks.push(0);
        self.placed.push([(END, 0); 2]);
        self.met.len() as u32 - 1
    }
}

/// Goes through the sequences, those known before the first one that is told included.
pub struct Teller {
    told: Told,
    choices: [Choice<TRAITS>; 3],
    // The stations in the order the feed's sequences reach them, and whose sequences are told now
    reached: Vec<u32>,
    is_reached: Vec<u16>,
    at: usize,
    here: u32,
    feed: u16,
    new_before: u32,
    candidates: Vec<u32>,
}

impl Default for Teller {
    fn default() -> Self {
        Teller {
            told: Told::default(),
            choices: [Choice::new(), Choice::new(), Choice::new()],
            reached: Vec::new(),
            is_reached: Vec::new(),
            at: 0,
            here: 0,
            feed: u16::MAX,
            new_before: 0,
            candidates: Vec::new(),
        }
    }
}

impl Teller {
    /// Takes over the stations known before: the first ones of the columns.
    #[inline(never)]
    pub fn know(&mut self, c: &Timetable, stations: usize) {
        self.told.places.first(c, stations);
        for _ in 0..stations { self.told.add_station(); }
        self.is_reached = vec![u16::MAX; stations];
    }

    pub fn stations(&self) -> usize {
        self.told.met.len()
    }

    /// Learns a sequence known before.
    pub fn learn(&mut self, number: u32, stops: &[u32]) {
        for &stop in stops {
            self.told.met[stop as usize] += 1;
            self.told.visited[stop as usize] = number;
        }
        self.told.learn(number, stops);
    }

    /// Begins a feed whose sequences known before stop at these stations.
    #[inline(never)]
    pub fn begin(&mut self, feed: u16, stations: Vec<u32>) {
        for &station in &stations { self.is_reached[station as usize] = feed; }
        (self.feed, self.reached, self.at) = (feed, stations, 0);
    }

    /// The next sequence, number i. truth: its stops when packing.
    pub fn tell<B: Bits>(
        &mut self, m: &mut Model<B>, c: &mut Timetable, i: usize, feed: u16, truth: &[u32],
    ) -> Vec<u32> {
        let Teller { told, choices, reached, is_reached, at, here, new_before, candidates, .. } = self;
        let mut stops: Vec<u32> = Vec::new();
        let mut likes = [Like::default(); 2];
        loop {
            // When packing, the answer that is right
            let is = match truth.get(stops.len()) {
                _ if B::UNPACKS => 0,
                None => END,
                Some(&stop) if stop as usize == told.met.len() => NEW,
                Some(&stop) => stop,
            };
            let mut answer = OTHER;
            if stops.is_empty() {
                let new_feed = feed != self.feed;
                if new_feed {
                    reached.clear();
                    *at = 0;
                    self.feed = feed;
                }
                while *at < reached.len() {
                    let contexts = told.begin_contexts(reached[*at], *here, i);
                    let here_too = u32::from(is == reached[*at]);
                    if m.decide(BEGIN, 1, here_too, &contexts, (*here).min(7)) == 1 {
                        answer = reached[*at];
                        break;
                    }
                    *at += 1;
                    *here = 0;
                }
                *here += 1;
                if answer == OTHER && m.decide(BEGIN, 2, u32::from(is == NEW), &[u32::from(new_feed)], 8) == 1 {
                    answer = NEW;
                }
            } else {
                let before = stops[stops.len() - 1];
                let says = likes.map(|like| told.says(like));
                for stage in 0..2 {
                    let known = &told.next[before as usize];
                    let choice = &mut choices[stage];
                    candidates.clear();
                    if stage == 0 {
                        // Mostly it is what followed before, or the most used way on
                        let most =
                            known.iter().max_by_key(|next| (next.times, next.used)).map_or(OTHER, |next| next.to);
                        let few = known.len() <= FEW;
                        for station in [says[0], says[1], most].into_iter().chain(
                            known.iter().take(if few { FEW } else { 0 }).map(|next| next.to)
                        ) {
                            if station < OTHER && !candidates.contains(&station) { candidates.push(station); }
                        }
                        candidates.extend([END, NEW]);
                    } else {
                        let tried = [
                            says[0],
                            says[1],
                            known.iter().max_by_key(|next| (next.times, next.used)).map_or(OTHER, |next| next.to),
                        ];
                        if known.len() <= FEW { break; }
                        candidates.extend(known.iter().map(|next| next.to).filter(|to| !tried.contains(to)));
                    }
                    candidates.push(OTHER);
                    told.weigh(i, &stops, candidates, likes, *new_before);
                    let place = candidates.iter().position(|&other| other == is).unwrap_or(candidates.len() - 1);
                    answer = candidates[choice.choose(m, &told.traits, place)];
                    if answer != OTHER { break; }
                }
            }
            if answer == END { break; }
            *new_before = *new_before << 1 | u32::from(answer == NEW);
            if answer == NEW {
                told.places.place(m, c, stops.last().copied(), stops.len().checked_sub(2).map(|second| stops[second]));
                answer = told.add_station();
                is_reached.push(u16::MAX);
            } else if answer == OTHER && stops.is_empty() {
                answer = m.number(RANK, is, &[9], 9).min(told.met.len() as u32 - 1);
            } else if answer == OTHER {
                let far = told.far(i, &stops, &c.sequences[..i]);
                let place =
                    choices[2].choose(m, &told.traits, far.iter().position(|&other| other == is).unwrap_or(far.len()));
                answer = far.get(place).copied().unwrap_or_else(
                    || {
                        let last = told.met.len() as u32 - 1;
                        last - m.number(RANK, last.wrapping_sub(is), &[8, context!(feed)], 8).min(last)
                    }
                );
            }
            // As the search engine takes none longer; damaged bytes would go on for ever
            assert!(stops.len() < MAX_STOPS, "The packed file is damaged");
            stops.push(answer);
            let station = answer as usize;
            told.met[station] += 1;
            told.visited[station] = i as u32;
            if is_reached[station] != feed { is_reached[station] = feed; reached.push(answer); }
            likes = [told.follow(likes[0], &stops, false), told.follow(likes[1], &stops, true)];
        }
        told.learn(i as u32, &stops);
        stops
    }
}

/// Where each feed's sequences begin: they are in the feeds' order, so their counts say each one's, a few bytes that
/// tell every part whose habits to expect.
fn feeds<B: Bits>(m: &mut Model<B>, kind: usize, c: &mut Timetable) {
    let mut sequence = 0;
    let mut feed = 0;
    c.sequence_feed.resize(c.sequences.len(), 0);
    while sequence < c.sequences.len() {
        let count =
            if B::UNPACKS { 0 } else { c.sequence_feed[sequence..].iter().take_while(|&&other| other == feed).count() };
        let count = m.number(kind, count as u32, &[100], 100) as usize;
        let end = (sequence + count.max(1)).min(c.sequences.len());
        c.sequence_feed[sequence..end].fill(feed);
        sequence = end;
        feed += 1;
    }
}

/// told: called after each sequence, with how many are told.
pub fn code<B: Bits>(m: &mut Model<B>, c: &mut Timetable, told: &mut dyn FnMut(&Timetable, usize)) {
    let count = m.count(COUNT, c.sequences.len(), &[0], 0);
    c.sequences.resize(count, Vec::new());
    feeds(m, COUNT, c);
    let mut teller = Teller::default();
    for i in 0..count {
        let truth = if B::UNPACKS { Vec::new() } else { std::mem::take(&mut c.sequences[i]) };
        c.sequences[i] = teller.tell(m, c, i, c.sequence_feed[i], &truth);
        told(c, i + 1);
    }
}
