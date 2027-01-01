//! The older file's trips as the update goes through them: with the days each still has, those that have passed left
//! out, so that a week without other changes is one decision per stop sequence.

use super::*;

const DAY_SECONDS: i32 = 86_400;
/// `PastDays.MAX_KEPT`.
const MAX_KEPT: i32 = 4;

/// The patterns met so far, each once.
#[derive(Default)]
pub(super) struct Known {
    pub(super) patterns: Patterns,
    numbers: Table,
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
    /// Each one's number in the older file.
    pub(super) trip: Vec<u32>,
    pub(super) sequence: Vec<u32>,
    pub(super) base: Vec<i32>,
    pub(super) profile: Vec<u32>,
    /// From today on; `NO_PATTERN` where no day is left.
    pub(super) days: Vec<u16>,
}

/// What is known of the older file's trips.
pub(super) struct OlderFile {
    /// The epoch day the sets of days begin with.
    pub(super) monday: i32,
    /// Tells the patterns that are new.
    pub(super) weeks: day_sets::Teller,
    pub(super) patterns: Known,
    pub(super) trips: OldTrips,
    /// The day after the last one of each feed's trips.
    pub(super) ends: Vec<usize>,
}

/// The older file's trips with the days each has left.
pub(super) fn old_trips<B: Bits>(
    m: &mut Model<B>, c: &Timetable, old: &Timetable, new: &Timetable, sequence_now: &[u32], feeds: usize, today: i32,
) -> OlderFile {
    let mut keys: Vec<u64> = (0..old.trip_sequence.len())
        .map(|trip| {
            let sequence = u64::from(sequence_now[old.trip_sequence[trip] as usize]);
            sequence << 44 | ((old.trip_base[trip] + (1 << 22)) as u64) << 20 | trip as u64
        })
        .collect();
    keys.sort_unstable();
    let (monday, weeks) = days::weeks(m, &new.days, feeds + 1);
    let mut patterns = Known::default();
    // By pattern and midnights passed, so that each is cut once: the number left plus 1, 0 before it is cut
    let mut cut = vec![0u32; old.days.len() * (MAX_KEPT as usize + 1)];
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
            *place = 1 + if set.is_empty() { u32::from(NO_PATTERN) } else { u32::from(patterns.number(&set)) };
        }
        let days = (*place - 1) as u16;
        if days != NO_PATTERN {
            let set = patterns.patterns.get(usize::from(days));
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
    OlderFile { monday, weeks, patterns, trips, ends }
}

/// How many midnights a trip passes until it leaves for the last time: so many days before today its pattern keeps.
#[inline(never)]
fn midnights(base: i32, profile: &[i32]) -> i32 {
    let (mut at, mut last) = (base, 0);
    for times in profile.chunks_exact(2) {
        if times[0] != NO_TIME {
            at += times[0];
        }
        if times[1] != NO_TIME {
            at += times[1];
            last = last.max(at);
        }
    }
    (last / DAY_SECONDS).clamp(0, MAX_KEPT)
}
