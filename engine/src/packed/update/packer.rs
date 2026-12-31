//! What only the packer of an update knows: which of the newer file's stations and trips each older one is. The models
//! are told these; a wrong match costs bytes, never a wrong timetable.

use super::*;

/// Stations farther apart than this are not taken for one that got another ID, in metres.
const MOST_APART_M: f64 = 1500.0;
// What a candidate for a gone station's place is put back by, in metres: an ID the older file has, another name
const KNOWN_ID_M: f64 = 200.0;
const OTHER_NAME_M: f64 = 300.0;
/// The side of the cells the stations are looked up by, so that neighbours lie at most one cell away: in degrees.
const CELL_DEGREES: f64 = 0.02;
const METRES_PER_DEGREE: f64 = 111_320.0;
/// A new trip takes a gone one's place if it leaves within so many seconds of it.
const NEAR_SECONDS: i32 = 30 * 60;
/// How often trips are matched again, each time knowing better what the days of others have become.
const ROUNDS: usize = 3;

/// What the packer knows of the newer file, in the numbers of the timetable of both.
#[derive(Default)]
pub(super) struct Truth {
    pub(super) new: Timetable,
    /// Whether each older station is still there.
    pub(super) stays: Vec<bool>,
    /// The newer file's station that took each gone one's place; `NONE` for none, and for those that stay.
    pub(super) successor: Vec<u32>,
    /// Each older station's number in the newer file; `NONE` if it is gone.
    pub(super) station: Vec<u32>,
}

impl Truth {
    pub(super) fn of(old: &Timetable, new: &Timetable) -> Truth {
        let ids: HashMap<&Vec<u8>, u32> = new.ids.iter().enumerate().map(|(i, id)| (id, i as u32)).collect();
        let station: Vec<u32> = old.ids.iter().map(|id| ids.get(id).copied().unwrap_or(NONE)).collect();
        let stays = station.iter().map(|&at| at != NONE).collect();
        let successor = successors(old, new, &station);
        Truth { new: new.clone(), stays, successor, station }
    }
}

fn place(c: &Timetable, station: usize) -> (f64, f64) {
    (f64::from(f32::from_bits(c.latitudes[station])), f64::from(f32::from_bits(c.longitudes[station])))
}

fn cell((latitude, longitude): (f64, f64)) -> (i32, i32) {
    ((latitude / CELL_DEGREES) as i32, (longitude / CELL_DEGREES) as i32)
}

/// For each gone station, the one that is most likely the same under another ID: near, rather one the older file
/// doesn't know, rather one of its name.
fn successors(old: &Timetable, new: &Timetable, station: &[u32]) -> Vec<u32> {
    let known: HashSet<&Vec<u8>> = old.ids.iter().collect();
    let mut cells: HashMap<(i32, i32), Vec<u32>> = HashMap::new();
    for i in 0..new.ids.len() {
        cells.entry(cell(place(new, i))).or_default().push(i as u32);
    }
    (0..old.ids.len())
        .map(|i| {
            if station[i] != NONE {
                return NONE;
            }
            let at = place(old, i);
            let (up, right) = cell(at);
            let mut best = (f64::MAX, NONE);
            for up in up - 1..=up + 1 {
                for right in right - 1..=right + 1 {
                    for &other in cells.get(&(up, right)).into_iter().flatten() {
                        let (latitude, longitude) = place(new, other as usize);
                        let north = (latitude - at.0) * METRES_PER_DEGREE;
                        let east = (longitude - at.1) * METRES_PER_DEGREE * at.0.to_radians().cos();
                        let apart = (north * north + east * east).sqrt();
                        if apart > MOST_APART_M {
                            continue;
                        }
                        let is_known = known.contains(&new.ids[other as usize]);
                        let known_m = if is_known { KNOWN_ID_M } else { 0.0 };
                        let is_named_alike = new.names[other as usize] == old.names[i];
                        let score = apart + known_m + if is_named_alike { 0.0 } else { OTHER_NAME_M };
                        if score < best.0 {
                            best = (score, other);
                        }
                    }
                }
            }
            best.1
        })
        .collect()
}

/// Which feed most of each older one's sequences belong to now, or `feeds` for one that has none left.
pub(super) fn feeds_now(
    old_feeds: usize, feeds: usize, old_feed: &[u16], new_sequence: &[u32], new_feed: &[u16],
) -> Vec<usize> {
    let mut votes = vec![0u32; old_feeds * (feeds + 1)];
    for (i, &sequence) in new_sequence.iter().enumerate() {
        if sequence != NONE {
            votes[usize::from(old_feed[sequence as usize]) * (feeds + 1) + usize::from(new_feed[i])] += 1;
        }
    }
    votes
        .chunks_exact(feeds + 1)
        .map(|votes| {
            let voted = (0..feeds).rev().filter(|&other| votes[other] > 0);
            voted.max_by_key(|&other| votes[other]).unwrap_or(feeds)
        })
        .collect()
}

/// What the trips of a stop sequence are matched by: the sequence, the first time and the time profile.
type Key<'a> = (u32, i32, &'a [i32]);

/// What the days of the matched trips have become: by feed and old pattern, how many have each newer one.
type Usual = HashMap<(u16, u16), HashMap<u16, u32>>;

/// What [`matching`] matches by.
struct Matching<'a> {
    new: &'a Timetable,
    trips: &'a OldTrips,
    older: &'a Patterns,
    sets: &'a [Set],
    sequence_feed: &'a [u16],
    ends: &'a [usize],
}

/// Which trip of the newer file each of the older one's is, or `NONE`. Of several with the same stops and times, those
/// whose days changed as those of the others with the same days, then those that share most days.
#[allow(clippy::too_many_arguments)]
pub(super) fn matching(
    old: &Timetable, new: &Timetable, trips: &OldTrips, older: &Patterns, sets: &[Set], new_sequence: &[u32],
    sequence_feed: &[u16], ends: &[usize],
) -> Vec<u32> {
    let known = Matching { new, trips, older, sets, sequence_feed, ends };
    let mut theirs: HashMap<Key, Vec<u32>> = HashMap::new();
    for trip in 0..new.trip_sequence.len() {
        let sequence = new_sequence[new.trip_sequence[trip] as usize];
        if sequence != NONE {
            let profile = &new.profiles[new.trip_profile[trip] as usize];
            theirs.entry((sequence, new.trip_base[trip], profile)).or_default().push(trip as u32);
        }
    }
    let mut mine: HashMap<Key, Vec<usize>> = HashMap::new();
    for i in (0..trips.trip.len()).filter(|&i| trips.days[i] != NO_PATTERN) {
        let profile = &old.profiles[trips.profile[i] as usize];
        mine.entry((trips.sequence[i], trips.base[i], profile)).or_default().push(i);
    }
    let mut groups: Vec<(Key, Vec<usize>)> = mine.into_iter().collect();
    groups.sort_by_key(|(_, all)| all[0]);
    let mut usual = Usual::new();
    let mut matched = Vec::new();
    for round in 0..ROUNDS {
        matched = vec![NONE; trips.trip.len()];
        for (key, mine) in &groups {
            if let Some(theirs) = theirs.get(key) {
                known.match_group(key.0, mine, theirs, (round > 0).then_some(&usual), &usual, &mut matched);
            }
        }
        usual = known.usual(&matched);
    }
    matched
}

impl Matching<'_> {
    /// Matches the older trips of one key with the newer ones, the likeliest pairs first. `trusted` is what the days
    /// have become by the round before, none in the first.
    #[allow(clippy::too_many_arguments)]
    fn match_group(
        &self, sequence: u32, mine: &[usize], theirs: &[u32], trusted: Option<&Usual>, usual: &Usual,
        matched: &mut [u32],
    ) {
        let feed = self.sequence_feed[sequence as usize];
        let end = self.ends[usize::from(feed)];
        let mut pairs: Vec<(u32, usize, u32)> = Vec::new();
        for &i in mine {
            for &trip in theirs {
                let (before, days) = (self.trips.days[i], self.new.trip_days[trip as usize]);
                let (a, b) = (self.older.get(usize::from(before)), &self.sets[usize::from(days)]);
                let shared: u32 = a.iter().zip(b.iter()).map(|(a, b)| (a & b).count_ones()).sum();
                let apart: u32 = (0..end.div_ceil(64))
                    .map(|at| (a.get(at).unwrap_or(&0) ^ b.get(at).unwrap_or(&0)).count_ones())
                    .sum();
                let became = trusted.and_then(|usual| usual.get(&(feed, before)));
                let times = became.and_then(|now| now.get(&days)).copied().unwrap_or(0);
                let most = usual.get(&(feed, before)).and_then(|now| now.values().max()).copied().unwrap_or(0);
                let as_most = u32::from(times > 0 && times == most);
                pairs.push((as_most << 20 | (1000 + shared).saturating_sub(apart), i, trip));
            }
        }
        pairs.sort_by_key(|&(score, i, trip)| (std::cmp::Reverse(score), i, trip));
        let mut taken = HashSet::new();
        for (_, i, trip) in pairs {
            if matched[i] == NONE && taken.insert(trip) {
                matched[i] = trip;
            }
        }
    }

    fn usual(&self, matched: &[u32]) -> Usual {
        let mut usual = Usual::new();
        for (i, &trip) in matched.iter().enumerate().filter(|&(_, &trip)| trip != NONE) {
            let feed = self.sequence_feed[self.trips.sequence[i] as usize];
            let became = usual.entry((feed, self.trips.days[i])).or_default();
            *became.entry(self.new.trip_days[trip as usize]).or_default() += 1;
        }
        usual
    }
}

/// The newer file's other trips as [`times::code_new`] wants them: each with the gone one it takes the place of, the
/// one of its sequence that left at the nearest time.
pub(super) fn new_trips(
    new: &Timetable, trips: &OldTrips, matched: &[u32], gone: &[bool], new_sequence: &[u32],
) -> Vec<New> {
    let mut is_known = vec![false; new.trip_sequence.len()];
    for &trip in matched.iter().filter(|&&trip| trip != NONE) {
        is_known[trip as usize] = true;
    }
    let mut left: HashMap<u32, Vec<usize>> = HashMap::new();
    for i in (0..gone.len()).filter(|&i| gone[i]) {
        left.entry(trips.sequence[i]).or_default().push(i);
    }
    let mut made: Vec<New> = (0..new.trip_sequence.len())
        .filter(|&trip| !is_known[trip])
        .map(|trip| New {
            sequence: new_sequence[new.trip_sequence[trip] as usize],
            base: new.trip_base[trip],
            profile: new.trip_profile[trip],
            instead: NONE,
            truth: trip as u32,
        })
        .collect();
    made.sort_by_key(|trip| (trip.sequence, trip.base, trip.truth));
    for own in made.chunk_by_mut(|a, b| a.sequence == b.sequence) {
        let Some(left) = left.get(&own[0].sequence) else { continue };
        take_places(own, left, trips);
    }
    made.sort_by_key(|trip| (trip.sequence, trip.instead, trip.base, trip.truth));
    made
}

/// Gives the new trips of one sequence the places of its gone ones, the nearest pairs first.
fn take_places(own: &mut [New], left: &[usize], trips: &OldTrips) {
    let mut pairs: Vec<(i32, usize, usize)> = Vec::new();
    for (place, trip) in own.iter().enumerate() {
        for &i in left {
            let apart = (trip.base - trips.base[i]).abs();
            if apart <= NEAR_SECONDS {
                pairs.push((apart, place, i));
            }
        }
    }
    pairs.sort_unstable();
    let mut taken = HashSet::new();
    for (_, place, i) in pairs {
        if own[place].instead == NONE && taken.insert(i) {
            own[place].instead = i as u32;
        }
    }
}
