//! The trips of one sequence: what each source expects of the next leg of the trip being coded.

use super::*;

/// The arrivals and departures after the first time.
pub(super) fn offsets_of(profile: &[i32], offsets: &mut Vec<i32>) {
    let mut at = 0;
    offsets.clear();
    offsets.extend(profile.iter().map(|&time| {
        if time != NO_TIME {
            at += time;
        }
        at
    }));
}

/// How far a trip's times are told, and what is needed to go on.
#[derive(Clone, Copy)]
pub(super) struct Walk {
    pub(super) stop: usize,
    /// The departure there, after the first time.
    pub(super) at: i32,
    pub(super) train: Option<Train>,
    /// Which of the recent profiles is most like this trip.
    pub(super) similar: usize,
    pub(super) before: Pair,
    /// Whether it began when the last trip did and ran like that one so far: then it takes no less now, as such trips
    /// are sorted by their times.
    pub(super) tied: bool,
    /// Hashes of about the last 6 and the last 3 legs' times.
    pub(super) orders: [u32; 2],
    /// Whether the last legs took something else than expected, a bit each.
    pub(super) history: u32,
    /// How much longer than usual its new legs took.
    pub(super) pace: f32,
}

// What says how long the next leg takes: the train that left at the same minute, the most similar recent profile, and
// what was seen last at the place
pub(super) const TRAIN: usize = 0;

pub(super) const SIMILAR: usize = 1;

pub(super) const KEYS: usize = 5;

pub(super) const SOURCES: usize = KEYS + 2;

pub(super) const WEIGHTS: [u32; SOURCES] = [9, 8, 5, 5, 4, 3, 2];

/// So many guesses are asked for one after the other: the rest costs as much as a time told anew.
pub(super) const MOST_ASKED: usize = 2;

/// How often a pattern must have been right to be sure of the next leg.
pub(super) const SURE_PERCENT: u32 = 97;

/// What is expected of the next leg.
#[derive(Clone, Copy)]
pub(super) struct Guess {
    pub(super) pairs: [Pair; SOURCES],
    pub(super) expected: Pair,
    /// Which sources say so, and which say nothing.
    pub(super) votes: u32,
    pub(super) missing: u32,
    pub(super) train: Option<Train>,
    /// Else where to note this departure.
    pub(super) slot: u32,
}

impl Guess {
    /// Which sources agree, by number, and whether the last two legs were as expected.
    pub(super) fn pattern(&self, w: &Walk) -> usize {
        (hash(self.votes | self.missing << SOURCES, u32::from(w.history & 3 == 0)) >> (32 - PATTERN_BITS)) as usize
    }

    /// Whether to tell the leg together with those beside it: where so much agreed before, it nearly always was so.
    pub(super) fn sure(&self, w: &Walk, known: &Known) -> bool {
        let (hits, all) = known.patterns[self.pattern(w)];
        self.votes != 0 && hits * 100 >= all * SURE_PERCENT
    }
}

/// Times to ask for, each once, and who says so.
#[derive(Default)]
pub(super) struct Asks {
    pub(super) times: [i32; 24],
    pub(super) votes: [u32; 24],
    pub(super) count: usize,
    /// What it is at least, seconds.
    pub(super) least: i32,
}

impl Asks {
    pub(super) fn from(least: i32) -> Self {
        Asks { least, ..Asks::default() }
    }

    #[inline(never)]
    pub(super) fn add(&mut self, time: i32, source: usize) {
        if !(self.least.max(-600)..40000).contains(&time) { return; }
        if let Some(i) = self.times[..self.count].iter().position(|&other| other == time) {
            self.votes[i] |= 1 << source;
        } else if self.count < self.times.len() {
            (self.times[self.count], self.votes[self.count]) = (time, 1 << source);
            self.count += 1;
        }
    }
}

/// What may tell a time that no guess gave, or how far to trust those.
pub(super) struct Hints {
    pub(super) place: i32,
    pub(super) state: i32,
    pub(super) trust: i32,
    /// What else tells which of the times to ask for it is, and two that tell others.
    pub(super) a: i32,
    pub(super) b: i32,
    pub(super) c: i32,
    pub(super) likely: i32,
    pub(super) before: Pair,
}

/// One sequence's trips.
pub(super) struct Trips<'a> {
    pub(super) stops: &'a [u32],
    pub(super) legs: &'a [u32],
    pub(super) places: &'a [u32],
    pub(super) feed: u32,
    pub(super) unit: i32,
    /// The profiles of its trips so far, the last one first, and the trips' first times.
    pub(super) recent: Vec<u32>,
    /// Which profile came after each of these the last time.
    pub(super) after: Vec<u32>,
    pub(super) bases: Vec<i32>,
    /// The trip being coded: per stop the arrival and the departure after the first time.
    pub(super) offsets: Vec<i32>,
    pub(super) truth: Vec<i32>,
    /// Per leg where to note its departure.
    pub(super) slots: Vec<u32>,
    /// Whether the last trips ran wholly as expected, a bit each.
    pub(super) whole: u32,
    pub(super) path: Vec<(Walk, Guess)>,
}

impl<'a> Trips<'a> {
    pub(super) fn new(net: &'a Net<'a>, sequence: u32, feed: u32, unit: i32) -> Self {
        let stops = &net.sequences[sequence as usize][..];
        let legs = net.legs_of(sequence);
        Trips {
            stops, legs, places: net.places_of(sequence), feed, unit,
            recent: Vec::new(), after: Vec::new(), bases: Vec::new(), offsets: vec![0; 2 * stops.len()],
            truth: Vec::new(), slots: zeros(legs.len()), whole: 0, path: Vec::new(),
        }
    }

    /// Keeps the profile of a trip that is coded.
    pub(super) fn used(&mut self, profile: u32) {
        if let Some(after) = self.after.first_mut() { *after = profile; }
        let known = self.recent.iter().position(|&other| other == profile);
        if let Some(i) = known { self.recent.remove(i); }
        let after = known.map_or(NONE, |i| self.after.remove(i));
        self.recent.insert(0, profile);
        self.after.insert(0, after);
        self.recent.truncate(RECENT);
        self.after.truncate(RECENT);
    }

    pub(super) fn true_times(&mut self, profile: &[i32]) {
        offsets_of(profile, &mut self.truth);
    }

    /// What the next leg takes, by all that is known.
    pub(super) fn guess(&self, w: &Walk, base: i32, known: &Known) -> Guess {
        let leg = self.legs[w.stop];
        let time = base + w.at;
        let last = w.stop + 1 == self.legs.len();
        // Begins to fetch what the next leg asks for
        if let Some(&next) = self.places.get(w.stop + 1) { std::hint::black_box(known.lasts[next as usize].0[0]); }
        // The train that left at the same time
        let goes_on = |train: &Train| {
            known.net.legs_of(known.trips[train.trip as usize].sequence).get(train.stop) == Some(&leg)
        };
        let train = w.train.filter(goes_on).map_or_else(|| known.departure(leg, time), Ok);
        let (train, slot) = (train.ok(), train.err().unwrap_or(KNOWN as u32));
        let mut pairs = [NO_PAIR; SOURCES];
        let pair_of = |offsets: &[i32], stop: usize| {
            // Where it ends there is no departure
            let dwell = if last { 0 } else if 2 * stop + 4 >= offsets.len() { NO_TIME } else {
                offsets[2 * stop + 3] - offsets[2 * stop + 2]
            };
            (offsets[2 * stop + 2] - offsets[2 * stop + 1], dwell)
        };
        if let Some(Train { trip, stop }) = train {
            pairs[TRAIN] = pair_of(known.profile(known.trips[trip as usize].profile), stop);
        }
        if let Some(&similar) = self.recent.get(w.similar) {
            let its = known.profile(similar);
            pairs[SIMILAR] = pair_of(its, w.stop);
        }
        pairs[SOURCES - KEYS..].copy_from_slice(&known.recall(self.places[w.stop], time, w.orders));
        let least = self.least(w, known);
        for pair in &mut pairs { if *pair < least { *pair = NO_PAIR; } }
        let mut best = (0, NO_PAIR, 0);
        let mut missing = 0;
        for i in 0..SOURCES {
            if pairs[i].0 == NO_TIME { missing |= 1 << i; continue; }
            if best.2 >> i & 1 == 1 { continue; }
            let (mut votes, mut weight) = (0, 0);
            for other in i..SOURCES {
                if pairs[other] == pairs[i] { votes |= 1 << other; weight += WEIGHTS[other]; }
            }
            if weight > best.0 { best = (weight, pairs[i], votes); }
        }
        let mut expected = best.1;
        if expected.0 != NO_TIME && expected.1 == NO_TIME {
            expected.1 = known.before_leg[self.legs[w.stop + 1] as usize].saturating_sub(1) as i32;
        }
        expected = expected.max(least);
        Guess { pairs, expected, votes: best.2, missing, train, slot }
    }

    /// The state after a leg.
    pub(super) fn walk(&self, w: &Walk, guess: &Guess, took: Pair, known: &Known) -> Walk {
        let as_train = guess.pairs[TRAIN] == took;
        let mut next = Walk {
            stop: w.stop + 1,
            at: w.at + took.0 + took.1,
            train: guess.train.filter(|_| as_train).map(|train| Train { stop: train.stop + 1, ..train }),
            before: took,
            tied: w.tied && took == self.least(w, known),
            orders: orders_after(w.orders, took),
            history: w.history << 1 | u32::from(took != guess.expected),
            ..*w
        };
        if !self.recent.is_empty() && guess.pairs[SIMILAR] != took {
            next.similar = self.most_similar(next.stop, known);
        }
        next
    }

    /// The recent profile that ran like this trip for the longest time up to here, the last one of these.
    pub(super) fn most_similar(&self, stop: usize, known: &Known) -> usize {
        let mut best = (0, 0);
        for (r, &profile) in self.recent.iter().enumerate() {
            let its = known.profile(profile);
            let step = |of: &[i32], i: usize| (of[i] - of[i - 1], of[i + 1] - of[i]);
            let agrees = 1 + (1..=stop.min(20)).take_while(|back| {
                let i = 2 * (stop + 1 - back);
                step(its, i) == step(&self.offsets, i)
            }).count();
            if agrees > best.0 { best = (agrees, r); }
        }
        best.1
    }

    /// What the next leg takes at least.
    pub(super) fn least(&self, w: &Walk, known: &Known) -> Pair {
        if !w.tied { return NO_PAIR; }
        let its = known.profile(self.recent[0]);
        let i = 2 * w.stop + 2;
        (its[i] - its[i - 1], its[i + 1] - its[i])
    }

    pub(super) fn true_pair(&self, stop: usize) -> Pair {
        (self.truth[2 * stop + 2] - self.truth[2 * stop + 1], self.truth[2 * stop + 3] - self.truth[2 * stop + 2])
    }

    pub(super) fn set(&mut self, w: &Walk, took: Pair) {
        self.offsets[2 * w.stop + 2] = w.at + took.0;
        self.offsets[2 * w.stop + 3] = w.at + took.0 + took.1;
    }
}
