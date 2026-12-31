//! An update's new trips, and all trips put together.

use super::*;

pub(super) struct NewTimes {
    pub(super) made: Vec<New>,
    /// Each older profile's number now.
    pub(super) numbers: Vec<u32>,
}

/// The new trips, their times told by the models that learned the older ones.
pub(super) fn new_times<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, old: &Timetable, new: &Timetable, sequences: &Sequences, trips: &OldTrips,
    staying: &Staying,
) -> NewTimes {
    let Sequences { known: known_sequences, new: new_sequence, .. } = sequences;
    let known_sequences = *known_sequences;
    let Staying { kept, matched, .. } = staying;
    // New trips
    let is_gone: Vec<bool> = (0..kept.len()).map(|i| !kept[i] && trips.days[i] != NO_PATTERN).collect();
    let true_new = if B::UNPACKS { Vec::new() } else { new_trips(new, &trips, &matched, &is_gone, &new_sequence) };
    if !B::UNPACKS {
        c.profiles.clone_from(&new.profiles);
        c.trip_sequence = true_new.iter().map(|trip| trip.sequence).collect();
        c.trip_profile = true_new.iter().map(|trip| trip.profile).collect();
        c.trip_base = true_new.iter().map(|trip| trip.base).collect();
    }
    let before = Before {
        known_sequences,
        feeds: c.sequence_feed.clone(),
        trip_sequence: &trips.sequence,
        trip_base: &trips.base,
        trip_profile: &trips.profile,
        profiles: &old.profiles,
        gone: &is_gone,
    };
    let (made, profiles, numbers) = times::code_new(m, c, &before, &true_new);
    c.profiles = profiles;
    NewTimes { made, numbers }
}

/// All trips by sequence and time, with their days, qualities and marks: those that stay as they were told, the new
/// ones now.
pub(super) fn assemble<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, old: &Timetable, truth: &Truth, before: OlderFile, staying: Staying,
    times: NewTimes, feeds: usize,
) {
    let new = &truth.new;
    let OlderFile { monday, weeks, patterns: older, trips, ends } = before;
    let Staying { kept, days_known, told, now_days, true_sets, matched, .. } = staying;
    let NewTimes { made, numbers } = times;
    // All trips by sequence and time
    let mut keys: Vec<u64> = Vec::new();
    let mut add = |sequence: u32, base: i32, number: usize| keys.push(
        u64::from(sequence) << 44 | ((base + (1 << 22)) as u64) << 21 | number as u64
    );
    for i in 0..kept.len() { if kept[i] { add(trips.sequence[i], trips.base[i], i); } }
    for (i, trip) in made.iter().enumerate() { add(trip.sequence, trip.base, i | 1 << 20); }
    keys.sort_unstable();
    (c.trip_sequence, c.trip_profile, c.trip_base, c.trip_days) = Default::default();
    let mut was = Was {
        rare: bits(&old.rare, old.event_count()),
        access: [old.no_boarding.clone(), old.no_alighting.clone(), bits(&old.check_in, old.event_count())],
        ..Default::default()
    };
    let mut of =
        Older { patterns: older.patterns, of: Vec::new(), known: Vec::new(), usual: Vec::new(), ends, now: now_days };
    let starts = old.event_starts();
    let mut true_order: Vec<u32> = Vec::new();
    for key in keys {
        let i = key as usize & 0xf_ffff;
        let is_new = key >> 20 & 1 == 1;
        let from = if is_new { made[i].instead } else { i as u32 };
        c.trip_sequence.push((key >> 44) as u32);
        c.trip_base.push((key >> 21 & 0x7f_ffff) as i32 - (1 << 22));
        c.trip_profile.push(if is_new { made[i].profile } else { numbers[trips.profile[i] as usize] });
        let days = if is_new { NO_PATTERN } else { days_known[i] };
        c.trip_days.push(if days == NO_PATTERN { 0 } else { days });
        of.known.push(days != NO_PATTERN);
        of.usual.push(is_new);
        let (old_days, event, quality) = if from == NONE { (NO_PATTERN, NO_EVENT, 0) } else {
            let trip = trips.trip[from as usize] as usize;
            (trips.days[from as usize], starts[trip] as u32, old.trip_quality[trip])
        };
        of.of.push(old_days);
        was.first_event.push(event);
        was.quality.push(quality);
        if !B::UNPACKS { true_order.push(if is_new { made[i].truth } else { matched[i] }); }
    }
    if !B::UNPACKS {
        // What the new file has at these trips and their stops
        let trips: Vec<usize> = true_order.iter().map(|&trip| trip as usize).collect();
        let ordered = with_trips(new, &trips);
        c.unusual = ordered.unusual;
        (c.trip_quality, c.rare, c.no_boarding, c.no_alighting, c.check_in) = (
            ordered.trip_quality, ordered.rare, ordered.no_boarding, ordered.no_alighting, ordered.check_in,
        );
    }
    let mut teller = days::Teller::after(&c, feeds + 1, weeks, monday, &told.patterns, of);
    teller.others(
        m,
        c,
        |trip| if B::UNPACKS { &[][..] } else { &true_sets[usize::from(new.trip_days[true_order[trip] as usize])] },
    );
    teller.finish(m, c, &was);
    packed_stations::unusual(m, c);
}
