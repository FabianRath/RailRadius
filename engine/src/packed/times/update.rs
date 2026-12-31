//! The times of an update's new trips, told by the models of the whole file once they have learned the older one's.

use super::*;
use crate::packed::UPDATE_KINDS;

const UPDATE: usize = UPDATE_KINDS;

impl<'a> Known<'a> {
    /// Learns an update's trips known before, which get the first numbers. Answers where each sequence's begin.
    #[inline(never)]
    pub(super) fn know(&mut self, before: &Before, order: &[u32]) -> (Vec<usize>, Vec<u32>) {
        let mut from = vec![0usize; before.known_sequences + 1];
        for &sequence in before.trip_sequence { from[sequence as usize + 1] += 1; }
        for i in 0..before.known_sequences { from[i + 1] += from[i]; }
        let mut numbers = vec![NONE; before.profiles.len()];
        self.trips = vec![Trip { base: 0, profile: 0, sequence: 0 }; before.trip_sequence.len()];
        let mut offsets = Vec::new();
        for &sequence in order {
            let net = self.net;
            let (legs, places) = (net.legs_of(sequence), net.places_of(sequence));
            for trip in from[sequence as usize]..from[sequence as usize + 1] {
                let (base, profile) = (before.trip_base[trip], before.trip_profile[trip] as usize);
                offsets_of(&before.profiles[profile], &mut offsets);
                if numbers[profile] == NONE { numbers[profile] = self.number(&offsets); }
                self.trips[trip] = Trip { base, profile: numbers[profile], sequence };
                let mut orders = [0; 2];
                for (i, &leg) in legs.iter().enumerate() {
                    let at = offsets[2 * i + 1];
                    let time = base + at;
                    if self.begins[leg as usize] == 1 {
                        self.leaving[leg as usize].push(time as u64);
                        if before.gone[trip] && i == 0 { self.gone_leaving[leg as usize].push(time as u64); }
                    }
                    if let Err(slot) = self.departure(leg, time) {
                        self.departures[slot as usize] = hash(leg, time as u32) >> 20 << 20 | (trip as u32 + 1);
                    }
                    let last = i + 1 == legs.len();
                    let took =
                        (offsets[2 * i + 2] - at, if last { 0 } else { offsets[2 * i + 3] - offsets[2 * i + 2] });
                    self.remember(places[i], time, orders, took);
                    orders = orders_after(orders, took);
                    if self.of_leg[leg as usize] == 0 {
                        let length = self.length(net.ends[leg as usize]);
                        self.took(before.feeds[sequence as usize].into(), length, took.0);
                    }
                    self.of_leg[leg as usize] = packed(took);
                    if !last { self.before_leg[legs[i + 1] as usize] = took.1.max(0) as u32 + 1; }
                }
            }
            self.told(sequence, 0);
            self.coded[sequence as usize] = (from[sequence as usize] as u32, from[sequence as usize + 1] as u32);
        }
        for times in &mut self.gone_leaving { sort(times); times.dedup(); }
        (from, numbers)
    }
}

/// What an update knows before its new trips are told: all sequences, the first ones with the older file's trips.
pub struct Before<'a> {
    pub known_sequences: usize,
    pub feeds: Vec<u16>, // of all sequences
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
    /// The gone trip it takes the place of, or NONE.
    pub instead: u32,
    /// Which trip of the new file it is; packing only.
    pub truth: u32,
}

/// The new trips. truth: they, when packing, by sequence, first those that take the place of a gone one in the order
/// of these, then the others by time; the columns' profiles are theirs then. Answers them, all profiles, and which of
/// these each of the older file's is.
#[inline(never)]
pub fn code_new<B: Bits>(
    m: &mut Model<B>, c: &mut Timetable, before: &Before, truth: &[New],
) -> (Vec<New>, Vec<Vec<i32>>, Vec<u32>) {
    let sequences = std::mem::take(&mut c.sequences);
    let count = before.known_sequences;
    let feeds = &before.feeds;
    let units = units(m, c, feeds);
    let order = coding_order(&sequences, feeds);
    let known_order: Vec<u32> = order.iter().copied().filter(|&sequence| (sequence as usize) < count).collect();
    let net = Net::new(&sequences);
    let mut keys = Vec::new();
    if !B::UNPACKS {
        for (i, &sequence) in before.trip_sequence.iter().enumerate() {
            add_departures(
                &mut keys,
                &net,
                sequence,
                before.trip_base[i],
                &before.profiles[before.trip_profile[i] as usize],
            );
        }
        for trip in truth {
            add_departures(&mut keys, &net, trip.sequence, trip.base, &c.profiles[trip.profile as usize]);
        }
        sort(&mut keys);
        keys.dedup();
    }
    let departure_bits = table_bits(m, keys.len());
    drop(keys);
    let profile_bits = table_bits(m, before.profiles.len() + c.profiles.len());
    let mut known = Known::new(&net, c, departure_bits, profile_bits);
    let (from, numbers) = known.know(before, &known_order);
    // Each sequence's true trips
    let mut group = vec![0usize; sequences.len() + 1];
    for trip in truth { group[trip.sequence as usize + 1] += 1; }
    for i in 0..sequences.len() { group[i + 1] += group[i]; }
    let mut made: Vec<New> = Vec::new();
    let mut shift = 0;
    let (mut any_before, mut taken_before) = (0u32, 0u32);
    for &sequence in &order {
        let feed = u32::from(feeds[sequence as usize]);
        let mut true_trips = truth[group[sequence as usize]..group[sequence as usize + 1]].iter().copied().peekable();
        let old = if (sequence as usize) < count { from[sequence as usize]..from[sequence as usize + 1] } else { 0..0 };
        let gone = before.gone[old.clone()].iter().filter(|&&gone| gone).count();
        if !old.is_empty() {
            let few = gone.min(6);
            let share = gone * 4 / old.len();
            let contexts = [
                context!(feed, few.min(2)),
                context!(few, share),
                context!(feed, any_before & 7, few.min(1)),
                context!(feed, few, share),
            ];
            let any = m.decide(UPDATE, 1, true_trips.peek().is_some().into(), &contexts, few as u32);
            any_before = any_before << 1 | any;
            if any == 0 { continue; }
        }
        let first = known.trips.len() as u32;
        let mut trips = Trips::new(&net, sequence, feed, units[feed as usize]);
        for trip in old.clone().rev() {
            if trips.recent.len() == RECENT { break; }
            let profile = known.trips[trip].profile;
            if !trips.recent.contains(&profile) { trips.recent.push(profile); trips.after.push(NONE); }
        }
        let leg = net.legs_of(sequence).first().copied();
        let mut leaving = leg.map_or(Vec::new(), |leg| std::mem::take(&mut known.leaving[leg as usize]));
        sort(&mut leaving);
        leaving.dedup();
        let mut tell =
            |m: &mut Model<B>, trips: &mut Trips, known: &mut Known, base: i32, instead: u32, new: Option<New>| {
            if let (false, Some(new)) = (B::UNPACKS, new) { trips.true_times(&c.profiles[new.profile as usize]); }
            trips.times(m, base, known);
            let profile = known.add(base, &trips.offsets, sequence, &trips.slots);
            trips.used(profile);
            made.push(New { sequence, base, profile, instead, truth: new.map_or(0, |new| new.truth) });
        };
        for trip in old.filter(|&trip| before.gone[trip]) {
            let new = true_trips.next_if(|new| new.instead == trip as u32);
            let contexts = [
                context!(feed, taken_before & 3), context!(taken_before & 15), context!(feed, gone.min(5)),
                context!(sequence, taken_before & 1),
            ];
            let is = m.decide(UPDATE, 2, new.is_some().into(), &contexts, taken_before & 3);
            taken_before = taken_before << 1 | is;
            if is == 0 { continue; }
            let own = new.map_or(0, |new| new.base - before.trip_base[trip]);
            let contexts =
                [context!(feed), context!(feed, shift), context!(sequence), context!(shift, taken_before & 7)];
            let mut told = 0;
            if m.decide(UPDATE, 3, (own != 0).into(), &contexts, 0) == 1 {
                told = shift;
                if shift == 0 || m.decide(UPDATE, 4, (own != shift).into(), &contexts, 0) == 1 {
                    let whole = m.decide(UPDATE, 5, (own % 60 == 0).into(), &contexts[..1], 0) == 1;
                    let unit = if whole { 60 } else { 1 };
                    told = unit * m.signed(
                        UPDATE + 1,
                        own / unit,
                        &[context!(whole), context!(whole, feed), context!(whole, sequence)],
                        whole.into(),
                    );
                }
                shift = told;
            }
            trips.used(known.trips[trip].profile);
            tell(m, &mut trips, &mut known, before.trip_base[trip] + told, trip as u32, new);
        }
        let gone_leaving = leg.map_or(Vec::new(), |leg| known.gone_leaving[leg as usize].clone());
        for i in 0.. {
            // A new sequence has at least one
            let new = true_trips.next();
            if i == 0 && (sequence as usize) < count
                && {
                    let few = trips.recent.len().min(4);
                    let contexts = [context!(feed), context!(gone.min(5)), context!(feed, few)];
                    m.decide(UPDATE, 6, new.is_some().into(), &contexts, 0) == 0
                }
            {
                break;
            }
            let Some(base) = trips.base(m, new.map(|new| new.base), &leaving, &gone_leaving) else { break };
            tell(m, &mut trips, &mut known, base, NONE, new);
            trips.bases.push(base);
        }
        if let Some(leg) = leg { known.leaving[leg as usize].append(&mut leaving); }
        if (sequence as usize) < count { continue; }
        known.told(sequence, first);
    }
    let profiles = known.profiles();
    c.sequences = sequences;
    (made, profiles, numbers)
}
