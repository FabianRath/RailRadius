//! Which of the older trips stay and which days they run now.

use super::*;

/// How many midnights a trip passes until it leaves for the last time, which many days before today are kept.
#[inline(never)]
pub(super) fn midnights(base: i32, profile: &[i32]) -> i32 {
    let (mut at, mut last) = (base, 0);
    for times in profile.chunks_exact(2) {
        if times[0] != NO_TIME { at += times[0]; }
        if times[1] != NO_TIME { at += times[1]; last = last.max(at); }
    }
    (last / DAY_SECONDS).clamp(0, MAX_KEPT)
}

/// The patterns met so far, each once.
#[derive(Default)]
pub(super) struct Known {
    pub(super) patterns: Patterns,
    pub(super) numbers: Table,
}

impl Known {
    pub(super) fn number(&mut self, set: &[u64]) -> u16 {
        let number = self.numbers.entry(hash_of(set.len(), |at| set[at]));
        if *number == 0 {
            self.patterns.push(set);
            *number = self.patterns.len() as u32;
        }
        (*number - 1) as u16
    }

    pub(super) fn find(&self, set: &[u64]) -> Option<u16> {
        self.numbers.get(hash_of(set.len(), |at| set[at])).checked_sub(1).map(|number| number as u16)
    }
}

/// The older file's trips, by sequence as numbered here, then by time.
#[derive(Default)]
pub(super) struct OldTrips {
    pub(super) trip: Vec<u32>, // its number there
    pub(super) sequence: Vec<u32>,
    pub(super) base: Vec<i32>,
    pub(super) profile: Vec<u32>,
    pub(super) days: Vec<u16>, // from today on; NO_PATTERN: none left
}


/// What is known of the older file's trips.
pub(super) struct OlderFile {
    pub(super) monday: i32,
    pub(super) weeks: super::super::day_sets::Teller,
    pub(super) patterns: Known,
    pub(super) trips: OldTrips,
    pub(super) ends: Vec<usize>,
}

/// Which of the older trips stay, and what the patterns they run on have become.
pub(super) struct Staying {
    pub(super) kept: Vec<bool>,
    pub(super) days_known: Vec<u16>,
    pub(super) told: Known,
    pub(super) now_days: Now,
    pub(super) true_sets: Vec<Set>,
    pub(super) matched: Vec<u32>,
}

/// The older file's trips with the days each has left, by sequence, then by time.
pub(super) fn old_trips<B: Bits>(
    m: &mut Model<B>, c: &Timetable, old: &Timetable, new: &Timetable, sequence_now: &[u32], feeds: usize, today: i32,
) -> OlderFile {
    // The older file's trips
    let mut keys: Vec<u64> = (0..old.trip_sequence.len()).map(|trip| {
        u64::from(
            sequence_now[old.trip_sequence[trip] as usize]
        ) << 44 | ((old.trip_base[trip] + (1 << 22)) as u64) << 20 | trip as u64
    }).collect();
    keys.sort_unstable();
    let (monday, weeks) = days::weeks(m, &new.days, feeds + 1);
    let mut older = Known::default();
    let mut cut = vec![0u32; old.days.len() * (MAX_KEPT as usize + 1)]; // pattern and midnights to a number and 1 more
    let mut trips = OldTrips::default();
    let mut ends = vec![0usize; feeds + 1];
    for key in keys {
        let trip = key as u32 & 0xf_ffff;
        let (at, sequence) = (trip as usize, (key >> 44) as u32);
        let profile = old.trip_profile[at];
        let kept = midnights(old.trip_base[at], &old.profiles[profile as usize]);
        let place = &mut cut[usize::from(old.trip_days[at]) * (MAX_KEPT as usize + 1) + kept as usize];
        if *place == 0 {
            let set = to_set(&old.days[usize::from(old.trip_days[at])], monday, (today - kept).max(monday));
            *place = 1 + if set.is_empty() { u32::from(NO_PATTERN) } else { u32::from(older.number(&set)) };
        }
        let days = (*place - 1) as u16;
        if days != NO_PATTERN {
            let set = older.patterns.get(usize::from(days));
            let end = 64 * set.len() - set[set.len() - 1].leading_zeros() as usize;
            let feed = &mut ends[usize::from(c.sequence_feed[sequence as usize])];
            *feed = (*feed).max(end);
        }
        trips.trip.push(trip);
        trips.sequence.push(sequence);
        trips.base.push(old.trip_base[at]);
        trips.profile.push(profile);
        trips.days.push(days);
    }
    OlderFile { monday, weeks, patterns: older, trips, ends }
}

/// Which of the older trips stay, and on which days they run now.
pub(super) fn staying<B: Bits>(
    m: &mut Model<B>, c: &Timetable, old: &Timetable, new: &Timetable, sequences: &Sequences, before: &mut OlderFile,
    feeds: usize,
) -> Staying {
    let Sequences { new: new_sequence, lost, .. } = sequences;
    let OlderFile { monday, weeks, patterns: older, trips, ends } = before;
    let monday = *monday;
    // Who stays, and on which days
    let true_sets: Vec<Set> = new.days.iter().map(|days| to_set(days, monday, i32::MIN)).collect();
    let matched = if B::UNPACKS {
        Vec::new()
    } else { matching(old, new, &trips, &older.patterns, &true_sets, &new_sequence, &c.sequence_feed, &ends) };
    let mut told = Known::default();
    let mut now_days = Now::default();
    let mut kept = vec![false; trips.trip.len()];
    let mut days_known = vec![NO_PATTERN; trips.trip.len()]; // of those that stay, unless they run on others than usual
    let mut listed: Vec<Vec<u16>> = vec![Vec::new(); feeds + 1]; // each feed's patterns, the last used first
    let mut choice = Choice::<TRAITS>::new();
    let (mut told_sequence, mut calm) = (NONE, false);
    let mut calm_before = vec![0u32; feeds + 1]; // whether the feed's last sequences were not, a bit each
    let mut history = 0u32; // of the sequence: whether the last trips stayed, and ran as usual
    let mut recent = vec![0u32; feeds + 1];
    let mut new_before = 0u32;
    for i in 0..trips.trip.len() {
        let sequence = trips.sequence[i];
        if trips.days[i] == NO_PATTERN || lost[sequence as usize] { continue; }
        let feed = usize::from(c.sequence_feed[sequence as usize]);
        let days = trips.days[i];
        let own = matched.get(i).copied().unwrap_or(NONE);
        if sequence != told_sequence {
            // Do all trips with these stops stay, on the usual days?
            told_sequence = sequence;
            history = 0x100;
            let all = trips.sequence[i..].partition_point(|&other| other == sequence);
            let is_calm = !B::UNPACKS && {
                let mut first: Vec<(u16, u16)> = Vec::new();
                (i..i + all).filter(|&i| trips.days[i] != NO_PATTERN).all(|i| matched[i] != NONE && {
                    let own = new.trip_days[matched[i] as usize];
                    match now_days.of(feed, trips.days[i]).first() {
                        Some(&usual) => told.patterns.get(usize::from(usual)) == &true_sets[usize::from(own)][..],
                        None => match first.iter().find(|&&(days, _)| days == trips.days[i]) {
                            Some(&(_, other)) => other == own,
                            None => { first.push((trips.days[i], own)); true }
                        },
                    }
                })
            };
            let size = log(all as u32);
            let contexts = rows![
                (feed), (feed, calm_before[feed] & 7), (feed, calm_before[feed] & 0xff), (feed, size), (feed, days),
                (calm_before[feed] & 7, size),
            ];
            calm = ask(m, TRIP, 3, is_calm.into(), &contexts, calm_before[feed] & 15) == 1;
            calm_before[feed] = calm_before[feed] << 1 | u32::from(!calm);
        }
        let twin = u32::from(i > 0 && trips.sequence[i - 1] == sequence && trips.base[i - 1] == trips.base[i]);
        let contexts = rows![
            (feed), (feed, days), (feed, history & 0x3ff), (sequence), (feed, recent[feed] & 0xff),
            (feed, days, history & 7, twin),
        ];
        let stays = if calm { 1 } else { ask(m, TRIP, 1, u32::from(own != NONE), &contexts, history & 15) };
        history = history << 2 | stays << 1;
        recent[feed] = recent[feed] << 1 | stays;
        if stays == 0 { continue; }
        kept[i] = true;
        let true_set = if B::UNPACKS { &[][..] } else { &true_sets[usize::from(new.trip_days[own as usize])][..] };
        let usual = now_days.of(feed, days).first().copied();
        if let Some(usual) = usual {
            let as_usual = u32::from(!B::UNPACKS && told.patterns.get(usize::from(usual)) == true_set);
            let contexts = rows![
                (feed), (feed, days), (feed, history & 0x3ff), (sequence), (days, history & 15, feed),
                (feed, days, trips.base[i] / 3600),
            ];
            let as_usual = if calm { 1 } else { ask(m, TRIP, 2, as_usual, &contexts, history & 15) };
            history |= as_usual;
            if as_usual == 1 { days_known[i] = usual; }
            continue;
        }
        // The first one with these days: as they were, as one the feed's trains have now, or new ones
        let before_set = older.patterns.get(usize::from(days));
        let end = ends[feed];
        let same = told.find(before_set);
        let mut candidates: Vec<Option<u16>> = vec![None];
        candidates.extend(
            listed[feed].iter().take(FEED_LISTED).filter(|&&other| Some(other) != same).map(|&other| Some(other))
        );
        candidates.push(None);
        let mut traits: Vec<u16> = Vec::with_capacity(TRAITS * candidates.len());
        let last = 64 * before_set.len() - before_set[before_set.len() - 1].leading_zeros() as usize;
        let to_end = ((end - last) / 7).min(7) as u32;
        for (place, candidate) in candidates.iter().enumerate() {
            let special = if place == 0 { 1 } else if candidate.is_none() { 2 } else { 0 };
            let differs = candidate.map_or(4, |other| differ(told.patterns.get(usize::from(other)), before_set, end));
            let near = candidate.map_or(9, |other| {
                let other = told.patterns.get(usize::from(other));
                (0..end).filter(|&day| has(other, day) != has(before_set, day)).take(8).count() as u32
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
        let place = if B::UNPACKS { 0 } else if true_set == before_set { 0 } else {
            told.find(true_set).and_then(
                |known| candidates.iter().position(|&candidate| candidate == Some(known))
            ).unwrap_or(candidates.len() - 1)
        };
        let place = choice.choose(m, &traits, place);
        new_before = new_before << 2 | if place == 0 { 1 } else if place + 1 == candidates.len() { 2 } else { 0 };
        let pattern = match candidates[place] {
            Some(known) => known,
            None if place == 0 => told.number(before_set),
            None => {
                let around = Around {
                    feed,
                    first: c.sequences[sequence as usize][0],
                    last: *c.sequences[sequence as usize].last().unwrap(),
                    sequence,
                    ..Default::default()
                };
                let set = weeks.tell(
                    m, &around, &told.patterns, [&listed[feed], &[], &[]], Some((before_set, end)), true_set,
                );
                told.number(&set)
            }
        };
        assert!(
            B::UNPACKS || told.patterns.get(usize::from(pattern)) == true_set,
            "A two patterns with one hash {true_set:?} {:?}",
            told.patterns.get(usize::from(pattern)),
        );
        now_days.add(feed, days, pattern);
        let list = &mut listed[feed];
        list.retain(|&other| other != pattern);
        list.insert(0, pattern);
        days_known[i] = pattern;
        history |= 1;
    }
    Staying { kept, days_known, told, now_days, true_sets, matched }
}
