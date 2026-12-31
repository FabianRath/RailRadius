//! An update's new trips, and all trips put together.

use super::*;

pub(super) struct NewTimes {
    made: Vec<New>,
    /// Each older profile's number now.
    numbers: Vec<u32>,
}

/// The new trips' times, told by the models that have learned the older trips'.
pub(super) fn new_times<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, old: &Timetable, new: &Timetable, sequences: &Sequences, trips: &OldTrips,
    staying: &Staying,
) -> NewTimes {
    let gone: Vec<bool> =
        (0..staying.kept.len()).map(|i| !staying.kept[i] && trips.days[i] != NO_PATTERN).collect();
    let truth = if B::UNPACKS { Vec::new() } else { new_trips(new, trips, &staying.matched, &gone, &sequences.new) };
    if !B::UNPACKS {
        c.profiles.clone_from(&new.profiles);
        c.trip_sequence = truth.iter().map(|trip| trip.sequence).collect();
        c.trip_profile = truth.iter().map(|trip| trip.profile).collect();
        c.trip_base = truth.iter().map(|trip| trip.base).collect();
    }
    let before = Before {
        known_sequences: sequences.known,
        feeds: c.sequence_feed.clone(),
        trip_sequence: &trips.sequence,
        trip_base: &trips.base,
        trip_profile: &trips.profile,
        profiles: &old.profiles,
        gone: &gone,
    };
    let (made, profiles, numbers) = times::code_new(m, c, &before, &truth);
    c.profiles = profiles;
    NewTimes { made, numbers }
}

/// A trip of the newer timetable: one that stays, by its place in `OldTrips`, or a new one, by its place among those.
#[derive(Clone, Copy)]
enum Source {
    Kept(usize),
    Made(usize),
}

/// All trips by sequence and time, with their days, qualities and marks: those that stay as they were told, the others
/// now.
#[allow(clippy::too_many_arguments)]
pub(super) fn assemble<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, old: &Timetable, truth: &Truth, before: OlderFile, staying: Staying,
    times: NewTimes, feeds: usize,
) {
    let new = &truth.new;
    let OlderFile { monday, weeks, trips, ends, .. } = before;
    let NewTimes { made, numbers } = times;
    let order = by_sequence_and_time(&trips, &staying.kept, &made);
    (c.trip_sequence, c.trip_profile, c.trip_base, c.trip_days) = Default::default();
    let access = [old.no_boarding.clone(), old.no_alighting.clone(), bits(&old.check_in, old.event_count())];
    let mut was = Was { rare: bits(&old.rare, old.event_count()), access, ..Default::default() };
    // What the days models know of the older trips; `usual` marks the new ones, which may run as usual
    let mut older = Older {
        patterns: before.patterns.patterns,
        of: Vec::new(),
        known: Vec::new(),
        usual: Vec::new(),
        ends,
        now: staying.now_days,
    };
    let starts = old.event_starts();
    // Which of the newer file's trips each one is; packing only
    let mut true_order: Vec<usize> = Vec::new();
    for source in order {
        let (sequence, base, profile, days, from, true_trip) = match source {
            Source::Kept(i) => {
                let profile = numbers[trips.profile[i] as usize];
                let matched = staying.matched.get(i).copied().unwrap_or(NONE);
                (trips.sequence[i], trips.base[i], profile, staying.days_known[i], i as u32, matched)
            }
            Source::Made(i) => {
                let trip = made[i];
                (trip.sequence, trip.base, trip.profile, NO_PATTERN, trip.instead, trip.truth)
            }
        };
        c.trip_sequence.push(sequence);
        c.trip_base.push(base);
        c.trip_profile.push(profile);
        c.trip_days.push(if days == NO_PATTERN { 0 } else { days });
        older.known.push(days != NO_PATTERN);
        older.usual.push(matches!(source, Source::Made(_)));
        let (old_days, event, quality) = if from == NONE {
            (NO_PATTERN, NO_EVENT, 0)
        } else {
            let trip = trips.trip[from as usize] as usize;
            (trips.days[from as usize], starts[trip] as u32, old.trip_quality[trip])
        };
        older.of.push(old_days);
        was.first_event.push(event);
        was.quality.push(quality);
        if !B::UNPACKS {
            true_order.push(true_trip as usize);
        }
    }
    if !B::UNPACKS {
        // What the newer file has at these trips and their stops
        let ordered = with_trips(new, &true_order);
        c.unusual = ordered.unusual;
        c.trip_quality = ordered.trip_quality;
        c.rare = ordered.rare;
        (c.no_boarding, c.no_alighting, c.check_in) = (ordered.no_boarding, ordered.no_alighting, ordered.check_in);
    }
    let mut teller = days::Teller::after(c, feeds + 1, weeks, monday, &staying.told.patterns, older);
    teller.others(m, c, |trip| {
        if B::UNPACKS { &[][..] } else { &staying.true_sets[usize::from(new.trip_days[true_order[trip]])] }
    });
    teller.finish(m, c, &was);
    packed_stations::unusual(m, c);
}

/// The staying and the new trips, by sequence, then by their first time; of two alike the older first.
fn by_sequence_and_time(trips: &OldTrips, kept: &[bool], made: &[New]) -> Vec<Source> {
    let staying = (0..kept.len()).filter(|&i| kept[i]).map(|i| (trips.sequence[i], trips.base[i], Source::Kept(i)));
    let new = made.iter().enumerate().map(|(i, trip)| (trip.sequence, trip.base, Source::Made(i)));
    let mut all: Vec<(u32, i32, Source)> = staying.chain(new).collect();
    all.sort_by_key(|&(sequence, base, source)| {
        let order = match source {
            Source::Kept(i) => (false, i),
            Source::Made(i) => (true, i),
        };
        (sequence, base, order)
    });
    all.into_iter().map(|(_, _, source)| source).collect()
}
