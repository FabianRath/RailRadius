//! Which of the older trips stay, and on which days they run now. Trip by trip, those of a stop sequence after each
//! other: whether all of them stay on the usual days, which most sequences do; else whether this one stays, whether it
//! runs as the trips that had its days before do now, and, for the first trip with its old days, which pattern took
//! their place.

use super::*;

/// Among so many of a feed's patterns one is looked for that takes an older one's place.
const FEED_LISTED: usize = 48;
/// How many numbers speak for or against each candidate of a pattern.
const TRAITS: usize = 7;

/// Which of the older trips stay, and what the patterns they run on have become.
pub(super) struct Staying {
    /// By trip of `OldTrips`.
    pub(super) kept: Vec<bool>,
    /// The pattern of those that stay; `NO_PATTERN` for one that runs on other days than usual, which `days` tells.
    pub(super) days_known: Vec<u16>,
    /// The newer patterns met so far.
    pub(super) told: Known,
    /// Which of them took the place of each older one.
    pub(super) now_days: Now,
    /// The newer file's patterns as sets of days, and which of its trips each older one is; writing only.
    pub(super) true_sets: Vec<Set>,
    pub(super) matched: Vec<u32>,
}

/// What both sides know as they go through the older trips, and what the trips before tell of the next one.
struct Walk<'a> {
    c: &'a Timetable,
    new: &'a Timetable,
    trips: &'a OldTrips,
    older: &'a Known,
    ends: &'a [usize],
    true_sets: &'a [Set],
    matched: &'a [u32],
    told: Known,
    now_days: Now,
    /// Each feed's newer patterns, the last used first.
    listed: Vec<Vec<u16>>,
    choice: Choice<TRAITS>,
    /// Whether all trips of this sequence stay on the usual days.
    calm: bool,
    /// Per feed whether its last sequences did not, a bit each.
    calm_before: Vec<u32>,
    /// Of the sequence: whether the last trips stayed, and ran as usual, two bits each.
    history: u32,
    /// Per feed whether its last trips stayed, a bit each.
    recent: Vec<u32>,
    /// Of the last patterns that took another's place: whether as before, another or a new one, two bits each.
    new_before: u32,
}

/// Which of the older trips stay, and on which days they run now.
pub(super) fn staying<B: Bits>(
    m: &mut Model<B>, c: &Timetable, old: &Timetable, new: &Timetable, sequences: &Sequences, before: &mut OlderFile,
    feeds: usize,
) -> Staying {
    let OlderFile { monday, weeks, patterns: older, trips, ends } = before;
    let true_sets: Vec<Set> = new.days.iter().map(|days| to_set(days, *monday, i32::MIN)).collect();
    let matched = if B::DECODES {
        Vec::new()
    } else {
        matching(old, new, trips, &older.patterns, &true_sets, &sequences.new, &c.sequence_feed, ends)
    };
    let mut walk = Walk {
        c,
        new,
        trips,
        older,
        ends,
        true_sets: &true_sets,
        matched: &matched,
        told: Known::default(),
        now_days: Now::default(),
        listed: vec![Vec::new(); feeds + 1],
        choice: Choice::new(),
        calm: false,
        calm_before: vec![0; feeds + 1],
        history: 0,
        recent: vec![0; feeds + 1],
        new_before: 0,
    };
    let mut kept = vec![false; trips.trip.len()];
    let mut days_known = vec![NO_PATTERN; trips.trip.len()];
    let mut sequence_told = NONE;
    for i in 0..trips.trip.len() {
        let sequence = trips.sequence[i];
        if trips.days[i] == NO_PATTERN || sequences.lost[sequence as usize] {
            continue;
        }
        let feed = usize::from(c.sequence_feed[sequence as usize]);
        if sequence != sequence_told {
            sequence_told = sequence;
            walk.history = 0x100;
            walk.calm = walk.is_calm(m, i, feed);
        }
        if !walk.stays(m, i, feed) {
            continue;
        }
        kept[i] = true;
        let true_set = if B::DECODES { &[][..] } else { &true_sets[usize::from(new.trip_days[matched[i] as usize])] };
        match walk.now_days.of(feed, trips.days[i]).first().copied() {
            Some(usual) => {
                if walk.runs_as_usual(m, i, feed, usual, true_set) {
                    days_known[i] = usual;
                }
            }
            None => days_known[i] = walk.new_pattern(m, weeks, i, feed, true_set),
        }
    }
    let Walk { told, now_days, .. } = walk;
    Staying { kept, days_known, told, now_days, true_sets, matched }
}

impl Walk<'_> {
    /// Whether all trips of the sequence that begins with this one stay, on the days their old ones have become.
    fn is_calm<B: Bits>(&mut self, m: &mut Model<B>, from: usize, feed: usize) -> bool {
        let trips = self.trips;
        let sequence = trips.sequence[from];
        let count = trips.sequence[from..].partition_point(|&other| other == sequence);
        let truth = !B::DECODES && self.all_stay_as_usual(from..from + count, feed);
        let (size, days, before) = (log(count as u32), trips.days[from], self.calm_before[feed]);
        // A feed is republished as a whole or not at all, and its changes come in runs of sequences; long sequences
        // and some days, such as a summer timetable's, change more often
        let contexts = rows![
            (feed), (feed, before & 7), (feed, before & 0xff), (feed, size), (feed, days), (before & 7, size),
        ];
        let calm = ask(m, TRIP, 3, truth.into(), &contexts, before & 15) == 1;
        self.calm_before[feed] = before << 1 | u32::from(!calm);
        calm
    }

    /// Writing only.
    fn all_stay_as_usual(&self, group: std::ops::Range<usize>, feed: usize) -> bool {
        // Old days met here for the first time, with what they become
        let mut first: Vec<(u16, u32)> = Vec::new();
        group.filter(|&i| self.trips.days[i] != NO_PATTERN).all(|i| {
            if self.matched[i] == NONE {
                return false;
            }
            let own = u32::from(self.new.trip_days[self.matched[i] as usize]);
            let days = self.trips.days[i];
            if let Some(&usual) = self.now_days.of(feed, days).first() {
                return self.told.patterns.get(usize::from(usual)) == &self.true_sets[own as usize][..];
            }
            match first.iter().find(|&&(other, _)| other == days) {
                Some(&(_, other)) => other == own,
                None => {
                    first.push((days, own));
                    true
                }
            }
        })
    }

    /// Whether the trip is in the newer file.
    fn stays<B: Bits>(&mut self, m: &mut Model<B>, i: usize, feed: usize) -> bool {
        let trips = self.trips;
        let (sequence, days, history) = (trips.sequence[i], trips.days[i], self.history);
        let stays = self.calm || {
            // Trips go when their line, their days or their neighbours go; of two that leave together, as an old and a
            // new variant of a train do, often one
            let twin = u32::from(i > 0 && trips.sequence[i - 1] == sequence && trips.base[i - 1] == trips.base[i]);
            let contexts = rows![
                (feed), (feed, days), (feed, history & 0x3ff), (sequence), (feed, self.recent[feed] & 0xff),
                (feed, days, history & 7, twin),
            ];
            let truth = u32::from(!B::DECODES && self.matched[i] != NONE);
            ask(m, TRIP, 1, truth, &contexts, history & 15) == 1
        };
        self.history = history << 2 | u32::from(stays) << 1;
        self.recent[feed] = self.recent[feed] << 1 | u32::from(stays);
        stays
    }

    /// Whether the trip's days have become what those of the trips before with the same old days have.
    fn runs_as_usual<B: Bits>(&mut self, m: &mut Model<B>, i: usize, feed: usize, usual: u16, truth: &[u64]) -> bool {
        let trips = self.trips;
        let (days, history) = (trips.days[i], self.history);
        let as_usual = self.calm || {
            // Exceptions come by line, by old days and by the time of day, as works at night do
            let contexts = rows![
                (feed), (feed, days), (feed, history & 0x3ff), (trips.sequence[i]), (days, history & 15, feed),
                (feed, days, trips.base[i] / 3600),
            ];
            let truth = u32::from(!B::DECODES && self.told.patterns.get(usize::from(usual)) == truth);
            ask(m, TRIP, 2, truth, &contexts, history & 15) == 1
        };
        self.history |= u32::from(as_usual);
        as_usual
    }

    /// The pattern that took the place of the trip's old days, told for the first trip with them: the old days as they
    /// were, a pattern the feed's trains have now, or a new one.
    fn new_pattern<B: Bits>(
        &mut self, m: &mut Model<B>, weeks: &mut day_sets::Teller, i: usize, feed: usize, truth: &[u64],
    ) -> u16 {
        let days = self.trips.days[i];
        let before_set = self.older.patterns.get(usize::from(days));
        let candidates = self.candidates(feed, before_set);
        let traits = self.traits(feed, before_set, &candidates);
        let truth_place = if B::DECODES || truth == before_set {
            0
        } else {
            let known = self.told.find(truth);
            let place = known.and_then(|known| candidates.iter().position(|&candidate| candidate == Some(known)));
            place.unwrap_or(candidates.len() - 1)
        };
        let place = self.choice.choose(m, &traits, truth_place);
        let kind = if place == 0 { 1 } else if place + 1 == candidates.len() { 2 } else { 0 };
        self.new_before = self.new_before << 2 | kind;
        let pattern = match candidates[place] {
            Some(known) => known,
            None if place == 0 => self.told.number(before_set),
            None => {
                let sequence = self.trips.sequence[i];
                let stops = &self.c.sequences[sequence as usize];
                let (first, last) = (stops[0], stops[stops.len() - 1]);
                let around = Around { feed, first, last, sequence, ..Default::default() };
                let older = Some((before_set, self.ends[feed]));
                let set = weeks.tell(m, &around, &self.told.patterns, [&self.listed[feed], &[], &[]], older, truth);
                self.told.number(&set)
            }
        };
        assert!(
            B::DECODES || self.told.patterns.get(usize::from(pattern)) == truth,
            "Two day patterns have one hash: {truth:?} and {:?}",
            self.told.patterns.get(usize::from(pattern)),
        );
        self.now_days.add(feed, days, pattern);
        let list = &mut self.listed[feed];
        list.retain(|&other| other != pattern);
        list.insert(0, pattern);
        self.history |= 1;
        pattern
    }

    /// The old days as they were (first, `None`), the feed's patterns last used, and a new one (last, `None`).
    fn candidates(&self, feed: usize, before_set: &[u64]) -> Vec<Option<u16>> {
        let same = self.told.find(before_set);
        let listed = self.listed[feed].iter().take(FEED_LISTED).filter(|&&other| Some(other) != same);
        std::iter::once(None).chain(listed.map(|&other| Some(other))).chain([None]).collect()
    }

    /// What speaks for each candidate to take the old days' place. A timetable that is published again mostly runs
    /// longer: so how it differs from the old days before their feed's end, in how many days, and how far that end is,
    /// say most, then how lately the pattern was used and whether the last ones were new.
    fn traits(&self, feed: usize, before_set: &[u64], candidates: &[Option<u16>]) -> Vec<u16> {
        let end = self.ends[feed];
        let last = 64 * before_set.len() - before_set[before_set.len() - 1].leading_zeros() as usize;
        let to_end = ((end - last) / 7).min(7) as u32;
        let new_before = self.new_before;
        let mut traits = Vec::with_capacity(TRAITS * candidates.len());
        for (place, candidate) in candidates.iter().enumerate() {
            let special = if place == 0 { 1 } else if candidate.is_none() { 2 } else { 0 };
            let set = candidate.map(|other| self.told.patterns.get(usize::from(other)));
            let differs = set.map_or(4, |set| differ(set, before_set, end));
            let near = set.map_or(9, |set| {
                (0..end).filter(|&day| has(set, day) != has(before_set, day)).take(8).count() as u32
            });
            let place = log(place as u32);
            let speaks = [
                special | differs << 2 | to_end << 5,
                special | place << 2 | differs << 5,
                context!(special, feed, differs) >> HASHED,
                near | special << 4 | place << 6,
                context!(special, new_before & 15, differs) >> HASHED,
                context!(feed, special, new_before & 3, near.min(2)) >> HASHED,
                context!(feed, special, to_end, differs) >> HASHED,
            ];
            traits.extend(speaks.map(|number| number as u16));
        }
        traits
    }
}
