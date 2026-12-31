//! The times of an update's new trips, told by the models of the whole file once they have learned the older one's:
//! sequence by sequence, whether it has new trips at all, which of its gone trips one takes the place of, leaving at
//! the same time or shifted, and then the others as the packed file tells a sequence's trips.

use super::*;
use crate::packed::UPDATE_KINDS;

const UPDATE: usize = UPDATE_KINDS;
const SHIFT: usize = UPDATE_KINDS + 1;

/// What an update knows before its new trips are told: all sequences, the first ones with the older file's trips.
pub struct Before<'a> {
    pub known_sequences: usize,
    /// Of all sequences.
    pub feeds: Vec<u16>,
    /// The older file's trips by sequence, then by time, and which of them are gone.
    pub trip_sequence: &'a [u32],
    pub trip_base: &'a [i32],
    pub trip_profile: &'a [u32],
    pub profiles: &'a [Vec<i32>],
    pub gone: &'a [bool],
}

/// A new trip.
#[derive(Clone, Copy)]
pub struct New {
    pub sequence: u32,
    pub base: i32,
    pub profile: u32,
    /// The gone trip it takes the place of, or `NONE`.
    pub instead: u32,
    /// Which trip of the new file it is; packing only.
    pub truth: u32,
}

impl<'a> Known<'a> {
    /// Learns an update's trips known before, which get the first numbers. Answers where each sequence's begin, and
    /// each of their profiles' number here.
    #[inline(never)]
    fn know(&mut self, before: &Before, order: &[u32]) -> (Vec<usize>, Vec<u32>) {
        let mut from = vec![0usize; before.known_sequences + 1];
        for &sequence in before.trip_sequence {
            from[sequence as usize + 1] += 1;
        }
        for i in 0..before.known_sequences {
            from[i + 1] += from[i];
        }
        let mut numbers = vec![NONE; before.profiles.len()];
        self.trips = vec![Trip { base: 0, profile: 0, sequence: 0 }; before.trip_sequence.len()];
        let mut offsets = Vec::new();
        for &sequence in order {
            for trip in from[sequence as usize]..from[sequence as usize + 1] {
                let (base, profile) = (before.trip_base[trip], before.trip_profile[trip] as usize);
                offsets_of(&before.profiles[profile], &mut offsets);
                if numbers[profile] == NONE {
                    numbers[profile] = self.number(&offsets);
                }
                self.trips[trip] = Trip { base, profile: numbers[profile], sequence };
                self.learn(trip, &offsets, before);
            }
            self.told(sequence, 0);
            self.coded[sequence as usize] = (from[sequence as usize] as u32, from[sequence as usize + 1] as u32);
        }
        for times in &mut self.gone_leaving {
            sort(times);
            times.dedup();
        }
        (from, numbers)
    }

    /// Notes what a trip known before took on each leg, as if it had just been told.
    fn learn(&mut self, trip: usize, offsets: &[i32], before: &Before) {
        let Trip { base, sequence, .. } = self.trips[trip];
        let net = self.net;
        let (legs, places) = (net.legs_of(sequence), net.places_of(sequence));
        let mut orders = [0; 2];
        for (i, &leg) in legs.iter().enumerate() {
            let at = offsets[2 * i + 1];
            let time = base + at;
            if self.begins[leg as usize] == 1 {
                self.leaving[leg as usize].push(time as u64);
                if before.gone[trip] && i == 0 {
                    self.gone_leaving[leg as usize].push(time as u64);
                }
            }
            if let Err(slot) = self.departure(leg, time) {
                self.departures[slot as usize] = hash(leg, time as u32) >> 20 << 20 | (trip as u32 + 1);
            }
            let last = i + 1 == legs.len();
            let took = (offsets[2 * i + 2] - at, if last { 0 } else { offsets[2 * i + 3] - offsets[2 * i + 2] });
            self.remember(places[i], time, orders, took);
            orders = orders_after(orders, took);
            if self.of_leg[leg as usize] == 0 {
                let length = self.length(net.ends[leg as usize]);
                self.took(before.feeds[sequence as usize].into(), length, took.0);
            }
            self.of_leg[leg as usize] = packed(took);
            if !last {
                self.before_leg[legs[i + 1] as usize] = took.1.max(0) as u32 + 1;
            }
        }
    }
}

/// How large the table of departures is: as many as the older and the new trips have. Packing only.
fn departure_count(net: &Net, before: &Before, truth: &[New], profiles: &[Vec<i32>]) -> usize {
    let mut keys = Vec::new();
    for (i, &sequence) in before.trip_sequence.iter().enumerate() {
        let times = &before.profiles[before.trip_profile[i] as usize];
        add_departures(&mut keys, net, sequence, before.trip_base[i], times);
    }
    for trip in truth {
        add_departures(&mut keys, net, trip.sequence, trip.base, &profiles[trip.profile as usize]);
    }
    sort(&mut keys);
    keys.dedup();
    keys.len()
}

/// What both sides keep as they go from sequence to sequence.
struct NewTrips<'a, 'n> {
    before: &'a Before<'a>,
    /// The new trips' profiles; packing only.
    true_profiles: &'a [Vec<i32>],
    known: Known<'n>,
    made: Vec<New>,
    /// By how much the last shifted trip was shifted, in seconds: a line's trips mostly move together.
    shift: i32,
    /// Whether the last sequences with older trips had new ones, a bit each.
    any_before: u32,
    /// Whether the last gone trips had one take their place, a bit each.
    taken_before: u32,
}

/// The new trips. `truth`: they, when packing, by sequence, first those that take the place of a gone one in the order
/// of these, then the others by time; the timetable's profiles are theirs then. Answers them, all profiles, and which
/// of these each of the older file's is.
#[inline(never)]
pub fn code_new<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, before: &Before, truth: &[New],
) -> (Vec<New>, Vec<Vec<i32>>, Vec<u32>) {
    let sequences = std::mem::take(&mut c.sequences);
    let feeds = &before.feeds;
    let units = units(m, c, feeds);
    let order = coding_order(&sequences, feeds);
    let is_known = |sequence: u32| (sequence as usize) < before.known_sequences;
    let known_order: Vec<u32> = order.iter().copied().filter(|&sequence| is_known(sequence)).collect();
    let net = Net::new(&sequences);
    let departures = if B::UNPACKS { 0 } else { departure_count(&net, before, truth, &c.profiles) };
    let departure_bits = table_bits(m, departures);
    let profile_bits = table_bits(m, before.profiles.len() + c.profiles.len());
    let mut known = Known::new(&net, c, departure_bits, profile_bits);
    let (from, numbers) = known.know(before, &known_order);
    // Where each sequence's new trips begin in `truth`
    let mut group = vec![0usize; sequences.len() + 1];
    for trip in truth {
        group[trip.sequence as usize + 1] += 1;
    }
    for i in 0..sequences.len() {
        group[i + 1] += group[i];
    }
    let mut all = NewTrips {
        before,
        true_profiles: &c.profiles,
        known,
        made: Vec::new(),
        shift: 0,
        any_before: 0,
        taken_before: 0,
    };
    for &sequence in &order {
        let at = sequence as usize;
        let old = if is_known(sequence) { from[at]..from[at + 1] } else { 0..0 };
        let truth = &truth[group[at]..group[at + 1]];
        let feed = u32::from(feeds[at]);
        if !old.is_empty() && !all.has_new(m, feed, old.clone(), !truth.is_empty()) {
            continue;
        }
        let trips = Trips::new(&net, sequence, feed, units[feed as usize]);
        all.tell_sequence(m, trips, sequence, old, truth);
    }
    let NewTrips { known, made, .. } = all;
    let profiles = known.profiles();
    c.sequences = sequences;
    (made, profiles, numbers)
}

impl NewTrips<'_, '_> {
    fn gone_among(&self, old: std::ops::Range<usize>) -> usize {
        self.before.gone[old].iter().filter(|&&gone| gone).count()
    }

    /// Whether a sequence with older trips has new ones.
    fn has_new<B: Bits>(&mut self, m: &mut Model<B>, feed: u32, old: std::ops::Range<usize>, truth: bool) -> bool {
        let (count, gone) = (old.len(), self.gone_among(old));
        let few = gone.min(6);
        let share = gone * 4 / count;
        // Mostly new trips come where others went, and a feed's changes come in runs of sequences
        let contexts = [
            context!(feed, few.min(2)),
            context!(few, share),
            context!(feed, self.any_before & 7, few.min(1)),
            context!(feed, few, share),
        ];
        let any = m.decide(UPDATE, 1, truth.into(), &contexts, few as u32);
        self.any_before = self.any_before << 1 | any;
        any == 1
    }

    /// The new trips of one sequence, whose older trips are `old`.
    fn tell_sequence<B: Bits>(
        &mut self, m: &mut Model<B>, mut trips: Trips, sequence: u32, old: std::ops::Range<usize>, truth: &[New],
    ) {
        let first = self.known.trips.len() as u32;
        // The profiles the older trips used last are what the new ones are like
        for trip in old.clone().rev() {
            if trips.recent.len() == RECENT {
                break;
            }
            let profile = self.known.trips[trip].profile;
            if !trips.recent.contains(&profile) {
                trips.recent.push(profile);
                trips.after.push(NONE);
            }
        }
        let leg = trips.legs.first().copied();
        let mut leaving = leg.map_or(Vec::new(), |leg| std::mem::take(&mut self.known.leaving[leg as usize]));
        sort(&mut leaving);
        leaving.dedup();
        let mut truth = truth.iter().copied().peekable();
        let gone = self.gone_among(old.clone());
        for trip in old.clone().filter(|&trip| self.before.gone[trip]) {
            let new = truth.next_if(|new| new.instead == trip as u32);
            if self.is_taken(m, sequence, trips.feed, gone, new.is_some()) {
                let base = self.shifted(m, sequence, trips.feed, trip, new);
                trips.used(self.known.trips[trip].profile);
                self.tell(m, &mut trips, sequence, base, trip as u32, new);
            }
        }
        let gone_leaving = leg.map_or(Vec::new(), |leg| self.known.gone_leaving[leg as usize].clone());
        let is_new_sequence = sequence as usize >= self.before.known_sequences;
        for i in 0.. {
            let new = truth.next();
            // A new sequence has at least one; a known one mostly has none beside those that took a gone one's place
            if i == 0 && !is_new_sequence {
                let few = trips.recent.len().min(4);
                let contexts = [context!(trips.feed), context!(gone.min(5)), context!(trips.feed, few)];
                if m.decide(UPDATE, 6, new.is_some().into(), &contexts, 0) == 0 {
                    break;
                }
            }
            let truth_base = new.map(|new| new.base);
            let Some(base) = trips.base(m, truth_base, &leaving, &gone_leaving) else { break };
            self.tell(m, &mut trips, sequence, base, NONE, new);
            trips.bases.push(base);
        }
        if let Some(leg) = leg {
            self.known.leaving[leg as usize].append(&mut leaving);
        }
        if is_new_sequence {
            self.known.told(sequence, first);
        }
    }

    /// Whether a new trip takes a gone one's place.
    fn is_taken<B: Bits>(&mut self, m: &mut Model<B>, sequence: u32, feed: u32, gone: usize, truth: bool) -> bool {
        let taken = self.taken_before;
        // A train whose times changed is replaced, all of a line's trains alike
        let contexts = [
            context!(feed, taken & 3),
            context!(taken & 15),
            context!(feed, gone.min(5)),
            context!(sequence, taken & 1),
        ];
        let is = m.decide(UPDATE, 2, truth.into(), &contexts, taken & 3);
        self.taken_before = taken << 1 | is;
        is == 1
    }

    /// When the trip that takes the gone one's place leaves: at the same time, shifted as the last shifted one was, or
    /// by a time of its own.
    fn shifted<B: Bits>(
        &mut self, m: &mut Model<B>, sequence: u32, feed: u32, gone: usize, truth: Option<New>,
    ) -> i32 {
        let base = self.before.trip_base[gone];
        let own = truth.map_or(0, |new| new.base - base);
        let shift = self.shift;
        // A new timetable moves a line's trains, or a feed's, by the same minutes
        let contexts =
            [context!(feed), context!(feed, shift), context!(sequence), context!(shift, self.taken_before & 7)];
        if m.decide(UPDATE, 3, (own != 0).into(), &contexts, 0) == 0 {
            return base;
        }
        let mut told = shift;
        if shift == 0 || m.decide(UPDATE, 4, (own != shift).into(), &contexts, 0) == 1 {
            let whole = m.decide(UPDATE, 5, (own % 60 == 0).into(), &contexts[..1], 0) == 1;
            let unit = if whole { 60 } else { 1 };
            let contexts = [context!(whole), context!(whole, feed), context!(whole, sequence)];
            told = unit * m.signed(SHIFT, own / unit, &contexts, whole.into());
        }
        self.shift = told;
        base + told
    }

    /// The times of one new trip.
    fn tell<B: Bits>(
        &mut self, m: &mut Model<B>, trips: &mut Trips, sequence: u32, base: i32, instead: u32, new: Option<New>,
    ) {
        if let (false, Some(new)) = (B::UNPACKS, new) {
            trips.true_times(&self.true_profiles[new.profile as usize]);
        }
        trips.times(m, base, &mut self.known);
        let profile = self.known.add(base, &trips.offsets, sequence, &trips.slots);
        trips.used(profile);
        self.made.push(New { sequence, base, profile, instead, truth: new.map_or(0, |new| new.truth) });
    }
}
