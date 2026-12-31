//! The day patterns, each trip's, and what may be done at each stop.
//!
//! A pattern is told where its first trip is met: which feed and train it is, and on which days the other trips of
//! that train run, says most about it. Trips come by sequence, then by time (`Timetable::packed_order`).
use super::DAY_KINDS;
use super::choice::{Choice, HASHED, TRAIT_BITS};
use super::coder::{Bits, Model};
use super::timetable::{Days, Timetable};
use super::day_sets::{self, Around, Patterns, Set, WEEK, add, has, meets};
use super::departures::{departures, fits, near, times};
use super::rides::{self, Was};
use super::table::{ByStation, Table};

const COUNT: usize = DAY_KINDS;
const OTHER: usize = DAY_KINDS + 12;

// A feed's calendar holds a few years at most
const MOST_WEEKS: usize = 1 << 11;
const TRAITS: usize = 15;
// So many of the patterns that took an older one's place are candidates
const SUCCESSORS: usize = 6;
const MOST_OTHERS: usize = 1000;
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
    ranks: [u8; 4], // place among those last used there
    recent: u8, // and in the feed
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
        // The high bits first into the low ones: a product alone keeps them where they are, and the next word can undo
        // it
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

/// What an update knows of its trips' days in the older file.
pub struct Older {
    /// The older file's patterns, the days that have passed cut off.
    pub patterns: Patterns,
    /// Each trip's there, or `NO_PATTERN` for a trip that had none to take over.
    pub of: Vec<u16>,
    /// The trips whose days the update has told already.
    pub known: Vec<bool>,
    /// The new trips, which take a gone one's days most of the time.
    pub usual: Vec<bool>,
    /// The day after the last one of each feed's older trips.
    pub ends: Vec<usize>,
    pub now: Now,
}

/// Which patterns took the place of each feed's older ones, the last used first.
#[derive(Default)]
pub struct Now {
    places: Table,
    lists: Vec<Vec<u16>>,
}

impl Now {
    pub fn of(&self, feed: usize, older: u16) -> &[u16] {
        match self.places.get((feed as u64) << 16 | u64::from(older) | 1 << 40) {
            0 => &[],
            place => &self.lists[place as usize - 1]
        }
    }

    pub fn add(&mut self, feed: usize, older: u16, pattern: u16) {
        let place = self.places.entry((feed as u64) << 16 | u64::from(older) | 1 << 40);
        if *place == 0 { self.lists.push(Vec::new()); *place = self.lists.len() as u32; }
        let list = &mut self.lists[*place as usize - 1];
        list.retain(|&other| other != pattern);
        list.insert(0, pattern);
    }
}

/// How two sets differ before a day: 1 the first has more, 2 less.
#[inline(never)]
pub fn differ(set: &[u64], other: &[u64], end: usize) -> u32 {
    let (mut more, mut less) = (0, 0);
    for at in 0..end.div_ceil(64).min(set.len().max(other.len())) {
        let mask = if end / 64 == at { (1 << (end % 64)) - 1 } else { u64::MAX };
        more |= word(set, at) & !word(other, at) & mask;
        less |= word(other, at) & !word(set, at) & mask;
    }
    u32::from(more != 0) | u32::from(less != 0) << 1
}

/// What the trips told so far say.
pub struct Told {
    is_told: Vec<bool>, // by trip
    older: Option<Older>,
    departures: ByStation,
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
    candidates: Vec<Candidate>,
    near: usize, // how many of them are told of first
    marks: Vec<(u32, u16)>, // each pattern's place among the trip's candidates
    traits: Vec<u16>,
}

impl Told {
    fn new(c: &Timetable, feeds: usize) -> Self {
        let stations = c.latitudes.len();
        Told {
            is_told: vec![false; c.trip_sequence.len()],
            older: None,
            departures: departures(c),
            patterns: Patterns::default(),
            whole: Table::new(),
            recent: vec![Vec::new(); feeds],
            popular: vec![Vec::new(); feeds],
            recent_first: vec![Recent::default(); stations],
            recent_last: vec![Recent::default(); stations],
            group: Vec::new(),
            of_profile: vec![NO_PATTERN; c.profiles.len()],
            together: Set::new(),
            usual: Set::new(),
            around: Around::default(),
            others: Vec::new(),
            same_left: 0,
            near_left: 0,
            before_new: 0,
            last_ranks: 0,
            second: NO_PATTERN,
            candidates: Vec::new(),
            near: 0,
            marks: vec![(u32::MAX, 0); 1 << 16],
            traits: Vec::new(),
        }
    }

    fn consider(&mut self, trip: usize, days: u16) -> &mut Candidate {
        let mark = &mut self.marks[usize::from(days)];
        if mark.0 != trip as u32 {
            *mark = (trip as u32, self.candidates.len() as u16);
            self.candidates.push(
                Candidate { days, rank: 15, used: 0, times: 0, near: NONE, ranks: [0; 4], recent: 31 }
            );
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
        (
            around.sequence, around.first, around.middle, around.last,
        ) = (sequence, origin, stops[stops.len() / 2], destination);
        around.same.clear();
        around.near.clear();
        self.others.clear();
        (self.same_left, self.near_left) = (0, 0);
        let legs = [0, (stops.len() - 1) / 2, stops.len().saturating_sub(2)];
        let mut leaves = [None; 3];
        times(
            c,
            trip,
            &mut |stop,
            seconds| for (time, &leg) in leaves.iter_mut().zip(&legs) { if stop == leg { *time = Some(seconds); } },
        );
        for (i, (&leg, time)) in legs.iter().zip(leaves).enumerate() {
            let Some(time) = time else { continue; };
            if leg + 1 >= stops.len() || legs[..i].contains(&leg) { continue; }
            near(&self.departures, trip, stops[leg], stops[leg + 1], time, NEAR_SECONDS, &mut |other, seconds| {
                // Far more than leave together anywhere; damaged bytes can make trips of one second without end
                let is_noted = self.others.iter().any(|&(_, known)| known == other as u32);
                if is_noted || self.others.len() >= MOST_OTHERS { return; }
                self.others.push((seconds.abs(), other as u32));
            });
        }
        self.others.retain(|&(seconds, other)| {
            let told = self.is_told[other as usize];
            if !told { if seconds == 0 { self.same_left += 1; } else { self.near_left += 1; } }
            else {
                add(
                    if seconds == 0 { &mut around.same } else { &mut around.near },
                    self.patterns.get(usize::from(c.trip_days[other as usize])),
                );
            }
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
        self.consider_successors(trip);
        self.near = self.candidates.len();
    }

    /// In an update, a trip that had other days is a candidate for what those days have become for other trips.
    fn consider_successors(&mut self, trip: usize) {
        let Some(older) = self.older.take() else { return };
        if older.of[trip] != NO_PATTERN {
            for &days in older.now.of(self.around.feed, older.of[trip]).iter().take(SUCCESSORS) {
                self.consider(trip, days);
            }
        }
        self.older = Some(older);
    }

    /// Adds what was used last at the trip's ends and in the feed.
    fn look_further(&mut self, trip: usize) {
        let (first, last) = (self.around.first as usize, self.around.last as usize);
        for (which, list) in [
            self.recent_first[first], self.recent_last[last], self.recent_first[last], self.recent_last[first],
        ].iter().enumerate() {
            for (rank, &days) in list.all().iter().enumerate() {
                self.consider(trip, days).ranks[which] = 1 + log(rank as u32) as u8;
            }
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
        let (alone, apart, left, feed) =
            (u32::from(around.same.is_empty()), u32::from(around.near.is_empty()), around.left, around.feed);
        let (before, step) = if self.group.is_empty() {
            (NO_PATTERN, NONE)
        } else { (c.trip_days[trip - 1], minutes(base - c.trip_base[trip - 1])) };
        let of_profile = self.of_profile[profile as usize];
        let empty = u32::from(self.usual.is_empty()) << 2 | u32::from(self.together.is_empty()) << 3;
        let first = u32::from(self.group.is_empty());
        let in_group = self.group.len().min(7) as u32;
        self.traits.clear();
        // In an update: the trip's older days, what they have become for others, their feed's end, and whether new
        let older = self.older.as_ref().filter(|older| older.of[trip] != NO_PATTERN).map(|older| {
            let now = older.now.of(feed, older.of[trip]);
            (older.patterns.get(usize::from(older.of[trip])), now, older.ends[feed], u32::from(older.usual[trip]))
        });
        let candidates = if further { &self.candidates[self.near..] } else { &self.candidates[..self.near] };
        for candidate in candidates {
            let days = usize::from(candidate.days);
            let set = self.patterns.get(days);
            let about = self.patterns.about(days);
            let length = log(about.days.into());
            let clash = u32::from(meets(set, &around.same)) * 2 + u32::from(meets(set, &around.near));
            // Do they and the other trips of this time make up a whole pattern?
            let whole = if alone == 1 { 15 } else if clash >= 2 { 14 } else {
                match self.whole.get(
                    hash_of(set.len().max(around.same.len()), |at| word(set, at) | word(&around.same, at))
                ) {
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
            // Whether the pattern's days touch those of the other trips of this time, or lie a week beside them
            let touches = if alone == 1 {
                16
            } else {
                let beside = next(from.wrapping_sub(1)) | next(to + 1) << 1;
                beside | next(from.wrapping_sub(WEEK)) << 2 | next(to + WEEK) << 3
            };
            let abuts = touches | length << 5;
            let hashed = context!(before, days) >> HASHED;
            let traits = if further {
                let ranks = candidate.ranks.map(u32::from);
                let recent = u32::from(candidate.recent);
                [
                    whole | clash << 4 | left << 6,
                    fit | clash << 4 | left << 6 | known << 10,
                    ranks[0] | ranks[1] << 3 | ranks[2] << 6 | ranks[3] << 9,
                    ranks[0] | first << 4,
                    ranks[1] | first << 4,
                    ranks[2] | ranks[3] << 4,
                    recent | first << 5,
                    length | left << 4 | clash << 8,
                    uses | first << 5 | clash << 6,
                    context!(days) >> HASHED,
                    hashed,
                    context!(feed, length, recent) >> HASHED,
                    abuts | clash << 9,
                    context!(feed, days) >> HASHED,
                ]
            } else {
                let outside = u32::from(candidate.rank == 15);
                let used = candidate.used as usize;
                let since = base - c.trip_base[used];
                let alike = if outside == 1 {
                    16
                } else {
                    let same_profile = u32::from(c.trip_profile[used] == profile);
                    same_profile | u32::from(since % 3600 == 0) << 1 | u32::from(since == 0) << 2
                } | known << 3;
                let ago = if outside == 1 { NONE } else { minutes(since) };
                let rank = u32::from(candidate.rank);
                let near = u32::from(candidate.near);
                [
                    whole | clash << 4 | left << 6 | outside << 10,
                    fit | clash << 4 | left << 6 | outside << 10,
                    outside << 4 | u32::from(near < 63) << 5 | clash << 6,
                    rank | in_group << 4 | clash << 7 | (alone * 2 + apart) << 9,
                    alike | rank.min(3) << 5 | clash << 7,
                    u32::from(ago) | u32::from(step) << 6 | u32::from(rank == 0) << 12,
                    u32::from(candidate.times) | uses << 4,
                    near | clash << 6,
                    context!(days) >> HASHED,
                    hashed,
                    abuts | clash << 9 | outside << 11,
                    rank | self.last_ranks << 4 | u32::from(step == 0) << 12,
                    context!(self.second, before, days) >> HASHED,
                    0,
                ]
            };
            self.traits.extend(traits.map(|number| number as u16));
            // A republished timetable mostly keeps a train's days and runs it longer: how the candidate differs from
            // the older days before their feed's end, and whether other trips' days became it, speak for it
            self.traits.push(older.map_or(0, |(before, now, end, usual)| {
                let place = now.iter().position(|&other| other == candidate.days).unwrap_or(6).min(6) as u32;
                1 + (differ(set, before, end) | place << 2 | usual << 5 | u32::from(further) << 6)
            }) as u16);
        }
        let new_profile = u32::from(of_profile == NO_PATTERN);
        let known = self.others.len().min(5);
        for answer in (0..if further { 1 } else { 2 }).map(|answer| answer + 2 * u32::from(further)) {
            let new = self.before_new;
            let others = [
                context!(answer, feed, new_profile, new),
                context!(answer, left, alone, apart, new_profile),
                context!(answer, feed, left, known, new_profile),
                context!(answer, in_group, new, new_profile),
                context!(answer, around.sequence, new_profile),
                context!(answer, feed, alone, in_group),
                context!(answer, feed, left, alone, apart, new_profile),
                context!(answer, candidates.len().min(12), in_group),
                context!(answer, feed),
                context!(answer, before),
                context!(answer, step, new_profile),
                context!(answer, around.first),
                context!(answer, around.last),
                context!(answer, self.last_ranks),
                context!(answer, new, left),
                context!(answer, older.map_or(2, |older| older.3), feed),
            ];
            self.traits.extend(others.map(|number| (number >> (HASHED + 2)) as u16 | 3 << (TRAIT_BITS - 2)));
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
            if popular.len() < POPULAR {
                popular.push(this);
            } else if let Some(least) = popular.iter_mut().min_by_key(|other| self.patterns.about(
                usize::from(other.0)
            ).uses) {
                if self.patterns.about(usize::from(least.0)).uses < uses { *least = this; }
            }
        }
        let recent = &mut self.recent[self.around.feed];
        let place =
            recent.iter().position(|&other| other == days).unwrap_or_else(|| { recent.push(days); recent.len() - 1 });
        recent.copy_within(..place, 1);
        recent[0] = days;
        self.recent_first[self.around.first as usize].add(days);
        self.recent_last[self.around.last as usize].add(days);
        self.of_profile[c.trip_profile[trip] as usize] = days;
        let rank = self.group.iter().position(|&(other, ..)| other == days).map_or(15, |place| place.min(14)) as u32;
        self.last_ranks = (self.last_ranks << 4 | rank) & 0xff;
        if let Some(&(before, ..)) = self.group.first() { self.second = before; }
        let place = self.group.iter().position(|&(other, ..)| other == days).unwrap_or_else(
            || { self.group.push((days, 0, 0)); self.group.len() - 1 }
        );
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
                true_days.map_or(
                    candidates.len() + 1,
                    |days| candidates.iter().position(|candidate| candidate.days == days).unwrap_or(candidates.len()),
                )
            };
            let place = choices[usize::from(further)].choose(m, &told.traits, place);
            
            answer = if place < candidates.len() {
                candidates[place].days
            } else if place == candidates.len() { ANOTHER } else { NEW };
            if answer != ANOTHER { break; }
        }
        told.before_new = (told.before_new << 1 | u32::from(answer == NEW)) & 7;
        if answer == NEW {
            let feed = told.around.feed;
            let (first, last) =
                (told.recent_first[told.around.first as usize], told.recent_last[told.around.last as usize]);
            // A new pattern of a trip that had days is mostly those days, longer
            let older = told.older.as_ref().filter(|older| older.of[trip] != NO_PATTERN);
            let older = older.map(|older| (older.patterns.get(usize::from(older.of[trip])), older.ends[feed]));
            let set = weeks.tell(
                m,
                &told.around,
                &told.patterns,
                [first.all(), last.all(), &told.recent[feed]],
                older,
                truth,
            );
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
        if let Some(older) = &mut told.older && older.of[trip] != NO_PATTERN {
            older.now.add(told.around.feed, older.of[trip], answer);
        }
        assert!(
            B::UNPACKS || told.patterns.get(usize::from(answer)) == truth,
            "two patterns with one hash: {truth:?} {:?}",
            told.patterns.get(usize::from(answer)),
        );
        told.learn(c, trip, answer);
    }
}

pub fn code<B: Bits>(m: &mut Model<B>, c: &mut Timetable) {
    assert!(B::UNPACKS || fits(c), "too large a timetable for the packed file");
    let trips = c.trip_sequence.len();
    let feeds = c.sequence_feed.last().map_or(1, |&feed| usize::from(feed) + 1);
    let (monday, weeks) = weeks(m, &c.days, feeds);
    let truth: Vec<Set> = c.days.iter().map(|days| to_set(days, monday, i32::MIN)).collect();
    let mut teller = Teller {
        told: Told::new(c, feeds),
        weeks,
        choices: [Choice::<TRAITS>::new(), Choice::<TRAITS>::new()],
        monday
    };
    c.trip_days.resize(trips, 0);
    for trip in 0..trips {
        let truth = truth.get(usize::from(c.trip_days[trip])).map_or(&[][..], |set| &set[..]);
        teller.tell(m, c, trip, truth);
    }
    teller.finish(m, c, &Was::default());
}

impl Teller {
    /// What an update goes on with: the patterns told so far, and the trips with them.
    #[inline(never)]
    pub fn after(
        c: &Timetable, feeds: usize, weeks: day_sets::Teller, monday: i32, patterns: &Patterns, older: Older,
    ) -> Self {
        let mut told = Told::new(c, feeds);
        for pattern in 0..patterns.len() { told.add_pattern(patterns.get(pattern)); }
        told.is_told.clone_from(&older.known);
        told.older = Some(older);
        Teller { told, weeks, choices: [Choice::<TRAITS>::new(), Choice::<TRAITS>::new()], monday }
    }

    /// The days of the trips not known. The known ones are gone through as well, sequence by sequence, so that the
    /// models know them as they know the trips they tell. `truth` answers each trip's days, when packing.
    #[inline(never)]
    pub fn others<'t, B: Bits>(&mut self, m: &mut Model<B>, c: &mut Timetable, truth: impl Fn(usize) -> &'t [u64]) {
        let trips = c.trip_sequence.len();
        let known = self.told.is_told.clone();
        let mut trip = 0;
        while trip < trips {
            let sequence = c.trip_sequence[trip];
            let end = trip + c.trip_sequence[trip..].iter().take_while(|&&other| other == sequence).count();
            let some = known[trip..end].iter().any(|known| !known);
            for trip in trip..end {
                if !known[trip] { self.tell(m, c, trip, truth(trip)); continue; }
                if some { self.told.look(c, trip); } else { self.told.look_shortly(c, trip); }
                let days = c.trip_days[trip];
                self.told.learn(c, trip, days);
            }
            trip = end;
        }
    }

    /// The columns' patterns, and what is told per trip or stop once the days are known.
    pub fn finish<B: Bits>(&mut self, m: &mut Model<B>, c: &mut Timetable, was: &Was) {
        let patterns = &self.told.patterns;
        if B::UNPACKS {
            c.days = (0..patterns.len()).map(|pattern| to_days(patterns.get(pattern), self.monday)).collect();
        }
        let starts = c.event_starts();
        rides::quality(m, c, was);
        rides::rare(m, c, &self.told.departures, &starts, patterns, was);
        rides::access(m, c, &starts, was);
    }
}

impl Told {
    /// Enough of `look` for `learn`, where nothing is told: a sequence without any trip to tell is most of them.
    fn look_shortly(&mut self, c: &Timetable, trip: usize) {
        let sequence = c.trip_sequence[trip];
        if trip == 0 || c.trip_sequence[trip - 1] != sequence { self.group.clear(); }
        self.together.clear();
        let stops = &c.sequences[sequence as usize];
        self.around.feed = c.sequence_feed[sequence as usize].into();
        (self.around.first, self.around.last) = (stops[0], stops[stops.len() - 1]);
    }
}
