//! What only the packer of an update knows: which of the new file's stations and trips each older one is.

use super::*;

/// What the packer knows of the new file, in the numbers of the timetable of both.
#[derive(Default)]
pub(super) struct Truth {
    pub(super) new: Timetable,
    /// Whether each old station stays, and the new file's station that took its place, or NONE.
    pub(super) stays: Vec<bool>,
    pub(super) successor: Vec<u32>,
    /// Each old station's number in the new file; NONE: gone.
    pub(super) station: Vec<u32>,
}


impl Truth {
    pub(super) fn of(old: &Timetable, new: &Timetable) -> Truth {
        let ids: HashMap<Vec<u8>, u32> = new.ids.iter().enumerate().map(|(i, id)| (id.clone(), i as u32)).collect();
        let known: std::collections::HashSet<&Vec<u8>> = old.ids.iter().collect();
        let station: Vec<u32> = old.ids.iter().map(|id| ids.get(id).copied().unwrap_or(NONE)).collect();
        let place = |c: &Timetable, i: usize| (
            f64::from(f32::from_bits(c.latitudes[i])),
            f64::from(f32::from_bits(c.longitudes[i])),
        );
        // A gone station's place is taken by the nearest one within some 100 m that is new, else by the nearest of all
        let mut near: HashMap<(i32, i32), Vec<u32>> = HashMap::new();
        let cell = |(y, x): (f64, f64)| ((y * 50.0) as i32, (x * 50.0) as i32);
        for i in 0..new.ids.len() { near.entry(cell(place(new, i))).or_default().push(i as u32); }
        let successor = (0..old.ids.len()).map(|i| {
            if station[i] != NONE { return NONE; }
            let at = place(old, i);
            let (up, right) = cell(at);
            let mut best = (f64::MAX, NONE);
            for up in up - 1..=up
                + 1 { for right in right - 1..=right + 1 { for &other in near.get(&(up, right)).into_iter().flatten() {
                let (y, x) = place(new, other as usize);
                let (y, x) = ((y - at.0) * 111_320.0, (x - at.1) * 111_320.0 * (at.0.to_radians()).cos());
                let length = (y * y + x * x).sqrt();
                if length > 1500.0 { continue; }
                let score = length + if known.contains(&new.ids[other as usize]) {
                    200.0
                } else { 0.0 } + if new.names[other as usize] == old.names[i] { 0.0 } else { 300.0 };
                if score < best.0 { best = (score, other); }
            } } }
            best.1
        }).collect();
        Truth { new: new.clone(), stays: station.iter().map(|&at| at != NONE).collect(), successor, station }
    }
}


/// Which feed most of each older one's sequences belong to now, or `feeds`; packing only.
pub(super) fn feeds_now(
    old_feeds: usize, feeds: usize, old_feed: &[u16], new_sequence: &[u32], new_feed: &[u16],
) -> Vec<usize> {
    let mut votes = vec![0u32; old_feeds * (feeds + 1)];
    for (i, &sequence) in new_sequence.iter().enumerate() {
        if sequence != NONE {
            votes[usize::from(old_feed[sequence as usize]) * (feeds + 1) + usize::from(new_feed[i])] += 1;
        }
    }
    votes.chunks_exact(feeds + 1).map(
        |votes| (0..feeds).rev().filter(|&other| votes[other] > 0).max_by_key(|&other| votes[other]).unwrap_or(feeds)
    ).collect()
}

/// Which trip of the new file each of the older one's is, or NONE; packing only. Of several ones with the same stops
/// and times those whose days changed as those of the others with the same days, then those that share most days.
#[allow(clippy::too_many_arguments)]
pub(super) fn matching(
    old: &Timetable, new: &Timetable, trips: &OldTrips, older: &Patterns, sets: &[Set], new_sequence: &[u32],
    sequence_feed: &[u16], ends: &[usize],
) -> Vec<u32> {
    let mut at: HashMap<(u32, i32, &[i32]), Vec<u32>> = HashMap::new();
    for trip in 0..new.trip_sequence.len() {
        let sequence = new_sequence[new.trip_sequence[trip] as usize];
        if sequence != NONE {
            at.entry(
                (sequence, new.trip_base[trip], &new.profiles[new.trip_profile[trip] as usize])
            ).or_default().push(trip as u32);
        }
    }
    let mut usual: HashMap<(u16, u16), HashMap<u16, u32>> = HashMap::new();
    let mut matched = Vec::new();
    for round in 0..3 {
        matched = vec![NONE; trips.trip.len()];
        let mut groups: HashMap<(u32, i32, &[i32]), Vec<usize>> = HashMap::new();
        for i in 0..trips.trip.len() {
            if trips.days[i] != NO_PATTERN {
                groups.entry(
                    (trips.sequence[i], trips.base[i], &old.profiles[trips.profile[i] as usize])
                ).or_default().push(i);
            }
        }
        let mut groups: Vec<_> = groups.into_iter().collect();
        groups.sort_by_key(|(_, all)| all[0]);
        for (key, mine) in groups {
            let Some(theirs) = at.get(&key) else { continue };
            let feed = sequence_feed[key.0 as usize];
            let end = ends[usize::from(feed)];
            let mut pairs: Vec<(u32, usize, u32)> = Vec::new();
            for &i in &mine { for &trip in theirs {
                let (before, days) = (trips.days[i], new.trip_days[trip as usize]);
                let (a, b) = (older.get(usize::from(before)), &sets[usize::from(days)]);
                let shared: u32 = a.iter().zip(b.iter()).map(|(a, b)| (a & b).count_ones()).sum();
                let apart: u32 = (0..end.div_ceil(64)).map(
                    |at| (a.get(at).unwrap_or(&0) ^ b.get(at).unwrap_or(&0)).count_ones()
                ).sum();
                let times = if round == 0 {
                    0
                } else { usual.get(&(feed, before)).and_then(|now| now.get(&days)).copied().unwrap_or(0) };
                let most = usual.get(&(feed, before)).and_then(|now| now.values().max()).copied().unwrap_or(0);
                pairs.push(
                    (u32::from(times > 0 && times == most) << 20 | (1000 + shared).saturating_sub(apart), i, trip)
                );
            } }
            pairs.sort_by_key(|&(score, i, trip)| (std::cmp::Reverse(score), i, trip));
            let mut taken = std::collections::HashSet::new();
            for (_, i, trip) in pairs { if matched[i] == NONE && taken.insert(trip) { matched[i] = trip; } }
        }
        usual.clear();
        for i in 0..matched.len() {
            if matched[i] != NONE {
                *usual.entry(
                    (sequence_feed[trips.sequence[i] as usize], trips.days[i])
                ).or_default().entry(new.trip_days[matched[i] as usize]).or_default() += 1;
            }
        }
    }
    matched
}

/// The new file's other trips as [`times::code_new`] wants them; packing only.
pub(super) fn new_trips(
    new: &Timetable, trips: &OldTrips, matched: &[u32], gone: &[bool], new_sequence: &[u32],
) -> Vec<New> {
    const NEAR_SECONDS: i32 = 30 * 60;
    let mut is_known = vec![false; new.trip_sequence.len()];
    for &trip in matched.iter().filter(|&&trip| trip != NONE) { is_known[trip as usize] = true; }
    let mut left: HashMap<u32, Vec<usize>> = HashMap::new();
    for i in (0..gone.len()).filter(|&i| gone[i]) { left.entry(trips.sequence[i]).or_default().push(i); }
    let mut made: Vec<New> = (0..new.trip_sequence.len()).filter(|&trip| !is_known[trip]).map(|trip| New {
        sequence: new_sequence[
            new.trip_sequence[trip] as usize
        ], base: new.trip_base[trip], profile: new.trip_profile[trip], instead: NONE, truth: trip as u32,
    }).collect();
    made.sort_by_key(|trip| (trip.sequence, trip.base, trip.truth));
    for own in made.chunk_by_mut(|a, b| a.sequence == b.sequence) {
        let Some(left) = left.get(&own[0].sequence) else { continue };
        let mut pairs: Vec<(i32, usize, usize)> = Vec::new();
        for (place, trip) in own.iter().enumerate() { for &i in left {
            let apart = (trip.base - trips.base[i]).abs();
            if apart <= NEAR_SECONDS { pairs.push((apart, place, i)); }
        } }
        pairs.sort_unstable();
        let mut taken = std::collections::HashSet::new();
        for (_, place, i) in pairs {
            if own[place].instead == NONE && !taken.contains(&i) { own[place].instead = i as u32; taken.insert(i); }
        }
    }
    made.sort_by_key(|trip| (trip.sequence, trip.instead, trip.base, trip.truth));
    made
}
