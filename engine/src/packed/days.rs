//! The day patterns, each trip's, and what may be done at each stop.
//!
//! A pattern is told where its first trip is met: which feed and train it is, and on which days the other trips of
//! that train run, says most about it. Trips come by sequence, then by time (`Timetable::packed_order`).
use super::DAY_KINDS;
use super::choice::{Choice, HASHED, TRAIT_BITS};
use super::coder::{Bits, Model};
use super::timetable::{Days, Timetable};
use super::day_sets::{self, Around, Patterns, Set, WEEK, add, has, meets};
use super::departures::{departures, fits, near, near_turns, times, turns};
use super::rides;
use super::table::{ByStation, Table};

const COUNT: usize = DAY_KINDS;
const OTHER: usize = DAY_KINDS + 12;

// A feed's calendar holds a few years at most
const MOST_WEEKS: usize = 1 << 11;
const TRAITS: usize = 15;
const NEAR_SECONDS: i32 = 7 * 60;
const STATION_RECENT: usize = 12;
const POPULAR: usize = 96;
const FEED_RECENT: usize = 24;
const SEQUENCE_RECENT: usize = 10;
const NONE: u8 = 63;
pub const NO_PATTERN: u16 = u16::MAX;
// Answers that are no candidate
const ANOTHER: u16 = u16::MAX - 1;
const NEW: u16 = u16::MAX;

/// A pattern a trip may well have, and what speaks for it.
#[derive(Clone, Copy)]
struct Candidate {
    days: u16,
    rank: u8, // among the sequence's patterns, the last used first
    times: u8, // how many of the sequence's trips have it
    used: u32, // the last of them
    near: u8, // minutes to the nearest trip with it
    turns: [u8; 4], // time to the nearest trip with it that ends or begins at the one or the other end
    ranks: [u8; 4], // place among those last used there
    recent: u8, // and in the feed
    derived: u8, // how it follows from the days of the trips of the same time
}

#[derive(Clone, Copy, Default)]
struct Recent {
    list: [u16; STATION_RECENT],
    count: u8,
}

impl Recent {
    fn all(&self) -> &[u16] {
        &self.list[..usize::from(self.count)]
    }

    fn add(&mut self, pattern: u16) {
        let place = self.all().iter().position(|&other| other == pattern).unwrap_or_else(|| {
            self.count = (self.count + 1).min(STATION_RECENT as u8);
            usize::from(self.count) - 1
        });
        self.list.copy_within(..place, 1);
        self.list[0] = pattern;
    }
}

fn log(number: u32) -> u32 {
    u32::BITS - number.leading_zeros()
}

/// A distance in time, coarser the longer it is.
fn minutes(seconds: i32) -> u8 {
    let minutes = seconds.unsigned_abs() / 60;
    if minutes < 16 { minutes as u8 } else { (16 + (minutes + 5) / 10).min(40) as u8 }
}

fn word(set: &[u64], at: usize) -> u64 {
    set.get(at).copied().unwrap_or(0)
}

/// The hash of so many words, whatever zeros end them.
#[inline(always)]
pub fn hash_of(count: usize, word: impl Fn(usize) -> u64) -> u64 {
    let (mut hash, mut all) = (1u64, 1);
    for at in 0..count {
        let word = word(at);
        // The high bits first into the low ones: a product alone keeps them where they are, and the next word can undo it
        hash ^= word;
        hash = (hash ^ hash >> 31).wrapping_mul(0x9E37_79B9_7F4A_7C15);
        hash ^= hash >> 29;
        if word != 0 { all = hash; }
    }
    all
}

/// The file's days as bits from the epoch day on, without those before the first one.
#[inline(never)]
pub fn to_set(days: &Days, from: i32, first: i32) -> Set {
    let mut set = Set::new();
    for day in 0..64 * days.words.len() {
        if !has(&days.words, day) || days.first_word * 64 + (day as i32) < first { continue; }
        let day = (days.first_word * 64 - from + day as i32) as usize;
        if set.len() <= day / 64 { set.resize(day / 64 + 1, 0); }
        set[day / 64] |= 1 << (day % 64);
    }
    set
}

#[inline(never)]
pub fn to_days(set: &[u64], from: i32) -> Days {
    let mut days = Days::default();
    for day in (0..64 * set.len()).filter(|&day| has(set, day)) {
        let day = from + day as i32;
        if days.words.is_empty() { days.first_word = day.div_euclid(64); }
        let word = (day.div_euclid(64) - days.first_word) as usize;
        days.words.resize(word + 1, 0);
        days.words[word] |= 1 << day.rem_euclid(64);
    }
    days
}

/// What the trips told so far say.
pub struct Told {
    is_told: Vec<bool>, // by trip
    departures: ByStation,
    begins: ByStation,
    ends: ByStation,
    patterns: Patterns,
    whole: Table, // each pattern's number and 1 more, by the hash of its days
    // The patterns used last: of each feed all, and of the trips that begin and end at a station
    recent: Vec<Vec<u16>>,
    popular: Vec<Vec<(u16, u64)>>, // the most used ones of each feed, and their first 64 days
    recent_first: Vec<Recent>,
    recent_last: Vec<Recent>,
    group: Vec<(u16, u32, u32)>, // this sequence's, with how often each was used and by which trip last
    of_profile: Vec<u16>,
    // The days of all trips of this sequence at this time so far, and those of the time before
    together: Set,
    usual: Set,
    around: Around,
    others: Vec<(i32, u32)>, // the trips at nearly this time
    same_left: u32,
    near_left: u32,
    before_new: u32,
    last_ranks: u32, // the places among the sequence's patterns of its last two trips' ones
    second: u16, // the pattern of the trip before the one before
    end: i32,
    candidates: Vec<Candidate>,
    near: usize, // how many of them are told of first
    marks: Vec<(u32, u16)>, // each pattern's place among the trip's candidates
    traits: Vec<u16>,
}

impl Told {
    fn new(c: &Timetable, feeds: usize) -> Self {
        Told {
            is_told: vec![false; c.trip_sequence.len()],
            departures: departures(c), begins: turns(c, false), ends: turns(c, true), patterns: Patterns::default(), whole: Table::new(),
            recent: vec![Vec::new(); feeds], popular: vec![Vec::new(); feeds], recent_first: vec![Recent::default(); c.latitudes.len()], recent_last: vec![Recent::default(); c.latitudes.len()],
            group: Vec::new(), of_profile: vec![NO_PATTERN; c.profiles.len()], together: Set::new(), usual: Set::new(), around: Around::default(), others: Vec::new(),
            same_left: 0, near_left: 0, before_new: 0, last_ranks: 0, second: NO_PATTERN, end: 0, candidates: Vec::new(), near: 0, marks: vec![(u32::MAX, 0); 1 << 16], traits: Vec::new(),
        }
    }

    fn consider(&mut self, trip: usize, days: u16) -> &mut Candidate {
        let mark = &mut self.marks[usize::from(days)];
        if mark.0 != trip as u32 {
            *mark = (trip as u32, self.candidates.len() as u16);
            self.candidates.push(Candidate { days, rank: 15, used: 0, times: 0, near: NONE, turns: [NONE; 4], ranks: [0; 4], recent: 31, derived: 0 });
        }
        &mut self.candidates[usize::from(mark.1)]
    }

    /// Looks at the trips around, and gathers the patterns of this sequence and those trips as candidates.
    fn look(&mut self, c: &Timetable, trip: usize) {
        let sequence = c.trip_sequence[trip];
        let base = c.trip_base[trip];
        let stops = &c.sequences[sequence as usize];
        let (origin, destination) = (stops[0], stops[stops.len() - 1]);
        let new_group = trip == 0 || c.trip_sequence[trip - 1] != sequence;
        if new_group || c.trip_base[trip - 1] != base {
            std::mem::swap(&mut self.usual, &mut self.together);
            self.together.clear();
        }
        if new_group { self.usual.clear(); self.group.clear(); self.last_ranks = 0xff; self.second = NO_PATTERN; }
        let around = &mut self.around;
        around.feed = c.sequence_feed[sequence as usize].into();
        (around.sequence, around.first, around.middle, around.last) = (sequence, origin, stops[stops.len() / 2], destination);
        around.same.clear();
        around.near.clear();
        self.others.clear();
        (self.same_left, self.near_left) = (0, 0);
        let legs = [0, (stops.len() - 1) / 2, stops.len().saturating_sub(2)];
        let mut leaves = [None; 3];
        self.end = times(c, trip, &mut |stop, seconds| for (time, &leg) in leaves.iter_mut().zip(&legs) { if stop == leg { *time = Some(seconds); } });
        for (i, (&leg, time)) in legs.iter().zip(leaves).enumerate() {
            let Some(time) = time else { continue; };
            if leg + 1 >= stops.len() || legs[..i].contains(&leg) { continue; }
            near(&self.departures, trip, stops[leg], stops[leg + 1], time, NEAR_SECONDS, &mut |other, seconds| {
                if self.others.iter().any(|&(_, known)| known == other as u32) { return; }
                self.others.push((seconds.abs(), other as u32));
            });
        }
        self.others.retain(|&(seconds, other)| {
            let told = self.is_told[other as usize];
            if !told { if seconds == 0 { self.same_left += 1; } else { self.near_left += 1; } }
            else { add(if seconds == 0 { &mut around.same } else { &mut around.near }, self.patterns.get(usize::from(c.trip_days[other as usize]))); }
            told
        });
        around.left = self.same_left.min(3) * 4 + self.near_left.min(3);
        around.rest.clear();
        around.rest.extend(self.usual.iter().enumerate().map(|(at, usual)| usual & !word(&self.together, at)));

        self.candidates.clear();
        for rank in 0..self.group.len().min(SEQUENCE_RECENT) {
            let (days, times, used) = self.group[rank];
            let candidate = self.consider(trip, days);
            (candidate.rank, candidate.times, candidate.used) = (rank.min(14) as u8, times.min(15) as u8, used);
        }
        for i in 0..self.others.len().min(100) {
            let (seconds, other) = self.others[i];
            let candidate = self.consider(trip, c.trip_days[other as usize]);
            candidate.near = candidate.near.min((seconds / 60) as u8);
        }
        let mut found = [(0u8, 0u32, 0i32); 24];
        let mut count = 0;
        for (turn, turns, station, second, after) in [(0, &self.ends, origin, base, false), (1, &self.begins, destination, self.end, true), (2, &self.begins, origin, base, false),
            (2, &self.begins, origin, base, true), (3, &self.ends, destination, self.end, false), (3, &self.ends, destination, self.end, true)] {
            near_turns(turns, station as usize, second, after, &self.is_told, &mut |other, gap| { found[count] = (turn, other as u32, gap); count += 1; });
        }
        for &(turn, other, gap) in &found[..count] {
            let known = &mut self.consider(trip, c.trip_days[other as usize]).turns[usize::from(turn)];
            *known = minutes(gap).min(*known);
        }
        if !self.around.same.is_empty() { self.derive(trip); }
        self.near = self.candidates.len();
    }

    /// The days left over from the time before, and those that make a pattern of here whole with the trips of this time.
    fn derive(&mut self, trip: usize) {
        let mut derived = [0u32; 13];
        let rest = &self.around.rest;
        derived[0] = self.whole.get(hash_of(rest.len(), |at| rest[at]));
        let here = self.group.iter().map(|&(days, ..)| days).take(6);
        let lately = self.recent[self.around.feed].iter().copied().take(6);
        for (i, days) in here.enumerate().chain((6..).zip(lately)) {
            let set = self.patterns.get(usize::from(days));
            derived[1 + i] = self.whole.get(hash_of(set.len(), |at| set[at] & !word(&self.around.same, at)));
        }
        for (i, days) in derived.into_iter().enumerate().filter(|&(_, days)| days != 0) {
            let candidate = self.consider(trip, days as u16 - 1);
            if candidate.derived == 0 { candidate.derived = if i == 0 { 1 } else if i < 7 { 2 } else { 3 }; }
        }
        // The gaps between their days
        let mut gaps = [(0usize, 0usize); 16];
        let mut count = 0;
        let same = &self.around.same;
        let mut from = usize::MAX;
        for day in 0..64 * same.len() {
            if !has(same, day) { continue; }
            if from != usize::MAX && day > from + 1 && day - from <= 11 && count < gaps.len() { gaps[count] = (from + 1, day); count += 1; }
            from = day;
        }
        for &(from, to) in &gaps[..count] {
            let below = |day: usize, at: usize| if day >= 64 * (at + 1) { u64::MAX } else if day <= 64 * at { 0 } else { (1 << (day - 64 * at)) - 1 };
            let days = self.whole.get(hash_of(to.div_ceil(64), |at| below(to, at) & !below(from, at)));
            if days == 0 { continue; }
            let candidate = self.consider(trip, days as u16 - 1);
            if candidate.derived == 0 { candidate.derived = 3; }
        }
        // The same with the feed's most used patterns
        for i in 0..self.popular[self.around.feed].len() {
            let (days, start) = self.popular[self.around.feed][i];
            if self.around.same[0] & !start != 0 { continue; }
            let set = self.patterns.get(usize::from(days));
            if (0..self.around.same.len()).any(|at| self.around.same[at] & !word(set, at) != 0) { continue; }
            let days = self.whole.get(hash_of(set.len(), |at| set[at] & !word(&self.around.same, at)));
            if days == 0 { continue; }
            let candidate = self.consider(trip, days as u16 - 1);
            if candidate.derived == 0 { candidate.derived = 3; }
        }
    }

    /// Adds what was used last at the trip's ends and in the feed.
    fn look_further(&mut self, trip: usize) {
        let (first, last) = (self.around.first as usize, self.around.last as usize);
        for (which, list) in [self.recent_first[first], self.recent_last[last], self.recent_first[last], self.recent_last[first]].iter().enumerate() {
            for (rank, &days) in list.all().iter().enumerate() { self.consider(trip, days).ranks[which] = 1 + log(rank as u32) as u8; }
        }
        for rank in 0..self.recent[self.around.feed].len().min(FEED_RECENT) {
            let days = self.recent[self.around.feed][rank];
            self.consider(trip, days).recent = log(rank as u32) as u8;
        }
        for i in 0..self.popular[self.around.feed].len().min(FEED_RECENT) {
            let (days, _) = self.popular[self.around.feed][i];
            self.consider(trip, days);
        }
    }

    /// The candidates' traits, and those of the other answers.
    fn weigh(&mut self, c: &Timetable, trip: usize, further: bool) {
        let (base, profile) = (c.trip_base[trip], c.trip_profile[trip]);
        let around = &self.around;
        let (alone, apart, left, feed) = (u32::from(around.same.is_empty()), u32::from(around.near.is_empty()), around.left, around.feed);
        let (before, step) = if self.group.is_empty() { (NO_PATTERN, NONE) } else { (c.trip_days[trip - 1], minutes(base - c.trip_base[trip - 1])) };
        let of_profile = self.of_profile[profile as usize];
        let empty = u32::from(self.usual.is_empty()) << 2 | u32::from(self.together.is_empty()) << 3;
        let first = u32::from(self.group.is_empty());
        let in_group = self.group.len().min(7) as u32;
        self.traits.clear();
        let candidates = if further { &self.candidates[self.near..] } else { &self.candidates[..self.near] };
        for candidate in candidates {
            let days = usize::from(candidate.days);
            let set = self.patterns.get(days);
            let about = self.patterns.about(days);
            let length = log(about.days.into());
            let clash = u32::from(meets(set, &around.same)) * 2 + u32::from(meets(set, &around.near));
            // Do they and the other trips of this time make up a whole pattern?
            let whole = if alone == 1 { 15 } else if clash >= 2 { 14 } else {
                match self.whole.get(hash_of(set.len().max(around.same.len()), |at| word(set, at) | word(&around.same, at))) {
                    0 => 0,
                    all => 1 + log(self.patterns.about(all as usize - 1).uses).min(12),
                }
            };
            let (mut more, mut less) = (0, 0);
            for at in 0..set.len().max(around.rest.len()) {
                more |= word(set, at) & !word(&around.rest, at);
                less |= word(&around.rest, at) & !word(set, at);
            }
            let fit = u32::from(more != 0) | u32::from(less != 0) << 1 | empty;
            let known = u32::from(of_profile == candidate.days);
            let uses = log(about.uses);
            let (from, to) = (usize::from(about.first), usize::from(about.last));
            let next = |day: usize| u32::from(has(&around.same, day));
            let abuts = if alone == 1 { 16 } else { next(from.wrapping_sub(1)) | next(to + 1) << 1 | next(from.wrapping_sub(WEEK)) << 2 | next(to + WEEK) << 3 } | length << 5;
            let hashed = context!(before, days) >> HASHED;
            let traits = if further {
                let ranks = candidate.ranks.map(u32::from);
                let recent = u32::from(candidate.recent);
                [whole | clash << 4 | left << 6, fit | clash << 4 | left << 6 | known << 10, ranks[0] | ranks[1] << 3 | ranks[2] << 6 | ranks[3] << 9, ranks[0] | first << 4, ranks[1] | first << 4,
                    ranks[2] | ranks[3] << 4, recent | first << 5, length | left << 4 | clash << 8, uses | first << 5 | clash << 6, context!(days) >> HASHED, hashed, context!(feed, length, recent) >> HASHED, abuts | clash << 9, 0, context!(feed, days) >> HASHED]
            } else {
                let outside = u32::from(candidate.rank == 15);
                let used = candidate.used as usize;
                let since = base - c.trip_base[used];
                let alike = if outside == 1 { 16 } else { u32::from(c.trip_profile[used] == profile) | u32::from(since % 3600 == 0) << 1 | u32::from(since == 0) << 2 } | known << 3;
                let ago = if outside == 1 { NONE } else { minutes(since) };
                let rank = u32::from(candidate.rank);
                let turns = candidate.turns.map(u32::from);
                let near = u32::from(candidate.near);
                let turning = turns.iter().fold(0, |all, &turn| all << 1 | u32::from(turn < 63));
                [whole | clash << 4 | left << 6 | outside << 10, fit | clash << 4 | left << 6 | outside << 10 | u32::from(candidate.derived) << 11, turns[0] | clash << 6 | outside << 8, turns[3] | clash << 6 | outside << 8,
                    turning | outside << 4 | u32::from(near < 63) << 5 | clash << 6, rank | in_group << 4 | clash << 7 | (alone * 2 + apart) << 9, alike | rank.min(3) << 5 | clash << 7,
                    u32::from(ago) | u32::from(step) << 6 | u32::from(rank == 0) << 12, u32::from(candidate.times) | uses << 4, near | clash << 6, context!(days) >> HASHED, hashed, abuts | clash << 9 | outside << 11, rank | self.last_ranks << 4 | u32::from(step == 0) << 12, context!(self.second, before, days) >> HASHED]
            };
            self.traits.extend(traits.map(|number| number as u16));
        }
        let new_profile = u32::from(of_profile == NO_PATTERN);
        let known = self.others.len().min(5);
        for answer in (0..if further { 1 } else { 2 }).map(|answer| answer + 2 * u32::from(further)) {
            let new = self.before_new;
            self.traits.extend([context!(answer, feed, new_profile, new), context!(answer, left, alone, apart, new_profile), context!(answer, feed, left, known, new_profile), context!(answer, in_group, new, new_profile),
                context!(answer, around.sequence, new_profile), context!(answer, feed, alone, in_group), context!(answer, feed, left, alone, apart, new_profile), context!(answer, candidates.len().min(12), in_group),
                context!(answer, feed), context!(answer, before), context!(answer, step, new_profile), context!(answer, around.first), context!(answer, around.last), context!(answer, self.last_ranks), context!(answer, new, left),
                ].map(|number| (number >> (HASHED + 2)) as u16 | 3 << (TRAIT_BITS - 2)));
        }
    }

    fn learn(&mut self, c: &mut Timetable, trip: usize, days: u16) {
        c.trip_days[trip] = days;
        self.is_told[trip] = true;
        let index = usize::from(days);
        add(&mut self.together, self.patterns.get(index));
        let uses = self.patterns.use_once(index);
        let popular = &mut self.popular[self.around.feed];
        if !popular.iter().any(|&(other, _)| other == days) {
            let this = (days, word(self.patterns.get(index), 0));
            if popular.len() < POPULAR { popular.push(this); } else if let Some(least) = popular.iter_mut().min_by_key(|other| self.patterns.about(usize::from(other.0)).uses) {
                if self.patterns.about(usize::from(least.0)).uses < uses { *least = this; }
            }
        }
        let recent = &mut self.recent[self.around.feed];
        let place = recent.iter().position(|&other| other == days).unwrap_or_else(|| { recent.push(days); recent.len() - 1 });
        recent.copy_within(..place, 1);
        recent[0] = days;
        self.recent_first[self.around.first as usize].add(days);
        self.recent_last[self.around.last as usize].add(days);
        self.of_profile[c.trip_profile[trip] as usize] = days;
        let rank = self.group.iter().position(|&(other, ..)| other == days).map_or(15, |place| place.min(14)) as u32;
        self.last_ranks = (self.last_ranks << 4 | rank) & 0xff;
        if let Some(&(before, ..)) = self.group.first() { self.second = before; }
        let place = self.group.iter().position(|&(other, ..)| other == days).unwrap_or_else(|| { self.group.push((days, 0, 0)); self.group.len() - 1 });
        let times = self.group[place].1 + 1;
        self.group.copy_within(..place, 1);
        self.group[0] = (days, times, trip as u32);
    }
}

/// Tells the days of one trip after the other.
pub struct Teller {
    pub told: Told,
    pub weeks: day_sets::Teller,
    choices: [Choice<TRAITS>; 2],
    monday: i32, // the epoch day the sets begin with
}

/// The first and the last day of the patterns, epoch days, or 0.
fn span(days: &[Days]) -> (i32, i32) {
    let some = || days.iter().filter(|days| !days.words.is_empty());
    let first = some().map(|days| days.first_word * 64 + days.words[0].trailing_zeros() as i32).min().unwrap_or(0);
    (first, some().map(|days| (days.first_word + days.words.len() as i32) * 64).max().unwrap_or(first))
}

/// Codes which days there are: the Monday the sets begin with, and what tells patterns.
#[inline(never)]
pub fn weeks<B: Bits>(m: &mut Model<B>, days: &[Days], feeds: usize) -> (i32, day_sets::Teller) {
    let (first, last) = if B::UNPACKS { (0, 0) } else { span(days) };
    let first = m.signed(COUNT, first, &[1], 1);
    let monday = first - (first + 3).rem_euclid(WEEK as i32); // the epoch day 0 was a Thursday
    let weeks = m.count(COUNT, ((last - monday) as u32).div_ceil(WEEK as u32) as usize, &[2], 2);
    assert!(weeks <= MOST_WEEKS, "The packed file is damaged");
    (monday, day_sets::Teller::new(feeds, weeks, (first - monday) as usize))
}

impl Told {
    /// A pattern's number; packing only.
    fn number(&self, set: &[u64]) -> Option<u16> {
        let number = self.whole.get(hash_of(set.len(), |at| set[at])).checked_sub(1)? as usize;
        // Rarely, two patterns have one place in the table
        if self.patterns.get(number) == set { return Some(number as u16); }
        (0..self.patterns.len()).find(|&number| self.patterns.get(number) == set).map(|number| number as u16)
    }

    fn add_pattern(&mut self, set: &[u64]) -> u16 {
        let number = self.patterns.len() as u16;
        *self.whole.entry(hash_of(set.len(), |at| set[at])) = u32::from(number) + 1;
        self.patterns.push(set);
        number
    }
}

impl Teller {
    /// The days of a trip. truth: they, when packing.
    fn tell<B: Bits>(&mut self, m: &mut Model<B>, c: &mut Timetable, trip: usize, truth: &[u64]) {
        let Teller { told, weeks, choices, .. } = self;
        let true_days = if B::UNPACKS { None } else { told.number(truth) };
        told.look(c, trip);
        let mut answer = NEW;
        for further in [false, true] {
            if further { told.look_further(trip); }
            told.weigh(c, trip, further);
            let from = if further { told.near } else { 0 };
            let candidates = &told.candidates[from..];
            let place = if B::UNPACKS { 0 } else {
                true_days.map_or(candidates.len() + 1, |days| candidates.iter().position(|candidate| candidate.days == days).unwrap_or(candidates.len()))
            };
            let place = choices[usize::from(further)].choose(m, &told.traits, place);
            
            answer = if place < candidates.len() { candidates[place].days } else if place == candidates.len() { ANOTHER } else { NEW };
            if answer != ANOTHER { break; }
        }
        told.before_new = (told.before_new << 1 | u32::from(answer == NEW)) & 7;
        if answer == NEW {
            let feed = told.around.feed;
            let (first, last) = (told.recent_first[told.around.first as usize], told.recent_last[told.around.last as usize]);
            let set = weeks.tell(m, &told.around, &told.patterns, [first.all(), last.all(), &told.recent[feed]], truth);
            answer = told.add_pattern(&set);
        } else if answer == ANOTHER {
            // One of the feed's others, the last used first, or another feed's by its number
            let true_days = true_days.unwrap_or(0);
            let recent = &told.recent[told.around.feed];
            let place = if B::UNPACKS { None } else { recent.iter().position(|&other| other == true_days) };
            let contexts = [context!(told.around.feed), context!(log(recent.len() as u32)), context!(told.around.left)];
            answer = match m.number(OTHER, place.map_or(0, |place| place as u32 + 1), &contexts, 0) {
                0 => m.symbol(OTHER + 1, u32::from(true_days), 16, &[0], 0) as u16,
                place => recent.get(place as usize - 1).copied().unwrap_or(0),
            };
        }
        assert!(B::UNPACKS || told.patterns.get(usize::from(answer)) == truth, "two patterns with one hash: {truth:?} {:?}", told.patterns.get(usize::from(answer)));
        told.learn(c, trip, answer);
    }
}

pub fn code<B: Bits>(m: &mut Model<B>, c: &mut Timetable) {
    assert!(B::UNPACKS || fits(c), "too large a timetable for the packed file");
    let trips = c.trip_sequence.len();
    let feeds = c.sequence_feed.last().map_or(1, |&feed| usize::from(feed) + 1);
    let (monday, weeks) = weeks(m, &c.days, feeds);
    let truth: Vec<Set> = c.days.iter().map(|days| to_set(days, monday, i32::MIN)).collect();
    let mut teller = Teller { told: Told::new(c, feeds), weeks, choices: [Choice::<TRAITS>::new(), Choice::<TRAITS>::new()], monday };
    c.trip_days.resize(trips, 0);
    for trip in 0..trips {
        let truth = truth.get(usize::from(c.trip_days[trip])).map_or(&[][..], |set| &set[..]);
        teller.tell(m, c, trip, truth);
    }
    teller.finish(m, c);
}

impl Teller {
    /// The columns' patterns, and what is told per trip or stop once the days are known.
    pub fn finish<B: Bits>(&mut self, m: &mut Model<B>, c: &mut Timetable) {
        let patterns = &self.told.patterns;
        if B::UNPACKS { c.days = (0..patterns.len()).map(|pattern| to_days(patterns.get(pattern), self.monday)).collect(); }
        let starts = c.event_starts();
        rides::quality(m, c);
        rides::rare(m, c, &self.told.departures, &starts, patterns);
        rides::access(m, c, &starts);
    }
}

