//! Each trip's stop sequence, first time and times, trip by trip. What is expected of a trip comes from the trains
//! coded before it: the one that leaves at the same minute (the same train on other days, or a longer or shorter
//! one), the last ones with the same stops, the nearest one of a sequence that shares many stops, and what was seen
//! last on each leg. As far as these agree one decision says that the trip runs so; else each leg is told by itself.
use super::TIME_KINDS;
use super::coder::{Bits, Model, among, hash};
use super::timetable::{NO_TIME, Timetable};

const MORE: usize = TIME_KINDS;
const BASE: usize = TIME_KINDS + 1;
const BASE_NEW: usize = TIME_KINDS + 2;
const ALL: usize = TIME_KINDS + 3;
const LEG: usize = TIME_KINDS + 4;
const RUN: usize = TIME_KINDS + 5;
const DWELL: usize = TIME_KINDS + 6;
const RUN_NEW: usize = TIME_KINDS + 7;
const DWELL_NEW: usize = TIME_KINDS + 8;

pub const NONE: u32 = u32::MAX;
const HOUR: i32 = 3600;
/// So many of a sequence's last different profiles are remembered.
const RECENT: usize = 32;
const LENGTHS: usize = 160;

/// What may predict a decision: three numbers, and one whose neighbours share a line of the coder's table.
type Row = [i32; 4];
const MOST_ROWS: usize = 4;

#[inline(never)]
fn hashed(rows: &[Row]) -> [(u32, u32); MOST_ROWS] {
    let mut contexts = [(0, 0); MOST_ROWS];
    for (context, &[a, b, c, number]) in contexts.iter_mut().zip(rows) {
        *context = among(context!(a, b, c), number as u32);
    }
    contexts
}

/// One decision; node: below 64.
#[inline(never)]
fn ask<B: Bits>(m: &mut Model<B>, kind: usize, node: u32, bit: bool, rows: &[Row], choice: u32) -> bool {
    m.decide_among(kind, node, bit.into(), &hashed(rows)[..rows.len()], choice) == 1
}

/// A number that may be below 0.
#[inline(never)]
fn number<B: Bits>(m: &mut Model<B>, kind: usize, value: i32, rows: &[Row], choice: u32) -> i32 {
    let contexts = hashed(rows).map(|(context, _)| context);
    m.signed(kind, value, &contexts[..rows.len()], choice)
}

/// Run and dwell, seconds.
type Pair = (i32, i32);
const NO_PAIR: Pair = (NO_TIME, NO_TIME);

/// 24 bits for the usual pairs, 0 for others: whole minutes, or up to 68 and 17 minutes to the second.
fn packed((run, dwell): Pair) -> u32 {
    if run % 60 == 0 && dwell % 60 == 0 && (0..60 << 12).contains(&run) && (0..60 << 10).contains(&dwell) {
        1 << 23 | (run as u32 / 60) << 10 | dwell as u32 / 60
    } else if (0..1 << 12).contains(&run) && (0..1 << 10).contains(&dwell) {
        1 << 22 | (run as u32) << 10 | dwell as u32
    } else {
        0
    }
}

fn unpacked(kept: u32) -> Pair {
    if kept == 0 { return NO_PAIR; }
    if kept >> 23 == 1 {
        ((kept >> 10 & 0xfff) as i32 * 60, (kept & 0x3ff) as i32 * 60)
    } else {
        ((kept >> 10 & 0xfff) as i32, (kept & 0x3ff) as i32)
    }
}

/// A table of zeros: one kind of table for all, as each kind has code of its own.
#[inline(never)]
fn zeros(count: usize) -> Vec<u32> {
    vec![0; count]
}

/// Sorts keys that hold a value in their low bits: one sort for everything here, as each kind takes kilobytes.
#[inline(never)]
fn sort(keys: &mut [u64]) {
    keys.sort_unstable();
}

/// Numbers equal keys alike, in ascending order. Each key holds its place in the low `PLACE_BITS`; answers the
/// numbers by place and the first key of each number.
#[inline(never)]
fn numbered(mut keys: Vec<u64>) -> (Vec<u32>, Vec<u64>) {
    sort(&mut keys);
    let mut numbers = vec![0; keys.len()];
    let mut firsts: Vec<u64> = Vec::new();
    for key in keys {
        if firsts.last().is_none_or(|first| first >> PLACE_BITS != key >> PLACE_BITS) { firsts.push(key); }
        numbers[key as usize & ((1 << PLACE_BITS) - 1)] = firsts.len() as u32 - 1;
    }
    (numbers, firsts)
}

// Up to 16 million stops of sequences, a million stations and a million different legs
const PLACE_BITS: u32 = 24;
const NUMBER_BITS: u32 = 20;
const NUMBER_MASK: u32 = (1 << NUMBER_BITS) - 1;

/// The legs of the sequences, numbered: from a station to the next one. And the places: a leg with the stop after it.
struct Net<'a> {
    sequences: &'a [Vec<u32>],
    /// Where each sequence's legs begin in the two after it.
    starts: Vec<usize>,
    legs: Vec<u32>,
    places: Vec<u32>,
    place_count: usize,
    ends: Vec<(u32, u32)>,
    /// The leg the other way, or none.
    back: Vec<u32>,
}

impl<'a> Net<'a> {
    fn new(sequences: &'a [Vec<u32>]) -> Self {
        let mut starts = vec![0];
        let mut keys = Vec::new();
        let key = |a: u32, b: u32, place: usize| {
            u64::from(a) << (PLACE_BITS + NUMBER_BITS) | u64::from(b & NUMBER_MASK) << PLACE_BITS | place as u64
        };
        for stops in sequences {
            for i in 1..stops.len() { keys.push(key(stops[i - 1], stops[i], keys.len())); }
            starts.push(keys.len());
        }
        let (legs, firsts) = numbered(keys);
        let stations = |key: &u64| {
            ((key >> (PLACE_BITS + NUMBER_BITS)) as u32, (key >> PLACE_BITS) as u32 & NUMBER_MASK)
        };
        let ends: Vec<(u32, u32)> = firsts.iter().map(stations).collect();
        let leg_of = |&(from, to): &(u32, u32)| ends.binary_search(&(to, from)).map_or(NONE, |leg| leg as u32);
        let back = ends.iter().map(leg_of).collect();
        let mut keys = Vec::with_capacity(legs.len());
        for sequence in 0..sequences.len() {
            for i in starts[sequence]..starts[sequence + 1] {
                keys.push(key(legs[i], if i + 1 < starts[sequence + 1] { legs[i + 1] } else { NONE }, i));
            }
        }
        let (places, firsts) = numbered(keys);
        let place_count = firsts.len();
        Net { sequences, starts, legs, places, place_count, ends, back }
    }

    fn legs_of(&self, sequence: u32) -> &[u32] {
        &self.legs[self.starts[sequence as usize]..self.starts[sequence as usize + 1]]
    }

    fn places_of(&self, sequence: u32) -> &[u32] {
        &self.places[self.starts[sequence as usize]..self.starts[sequence as usize + 1]]
    }
}

#[derive(Clone, Copy)]
struct Trip {
    base: i32,
    profile: u32,
    sequence: u32,
}

/// The last different times at a place, each with when it was: the pair, the minute of the hour, the time of the day,
/// and what the train took before, hashed.
#[derive(Clone, Copy)]
#[repr(align(64))]
struct Lasts([u64; 8]);

/// What was coded so far: the trips in the coding order, with their times.
struct Known<'a> {
    net: &'a Net<'a>,
    trips: Vec<Trip>,
    /// Per profile and stop the arrival and the departure, seconds after the trip's first time.
    offsets: Vec<i32>,
    starts: Vec<usize>,
    /// The profiles by their times: an open hash table of their numbers from 1.
    by_times: Vec<u32>,
    /// The trips that run a leg from a time on: an open hash table of trip numbers from 1, under 12 bits of the hash.
    departures: Vec<u32>,
    /// How many are noted there.
    noted: usize,
    /// Each sequence's trips, from and to.
    coded: Vec<(u32, u32)>,
    /// Where each leg was last run by a coded sequence, and for each such place the one before: places in the net's
    /// legs from 1, 0 for none. The same for the legs that leave each station.
    last_run: Vec<u32>,
    run_before: Vec<u32>,
    last_left: Vec<u32>,
    left_before: Vec<u32>,
    /// The sequence of each of the net's legs.
    sequence_at: Vec<u32>,
    lasts: Vec<Lasts>,
    /// The last times on each leg, packed, and the last dwell before each and a second.
    of_leg: Vec<u32>,
    before_leg: Vec<u32>,
    /// When trains leave on the legs that some sequence begins with.
    leaving: Vec<Vec<u64>>,
    begins: Vec<u32>,
    /// Each station's position, km east and north, how many sequences stop there, in powers of 2.
    positions: Vec<(f32, f32)>,
    size: Vec<u32>,
    /// How often a leg was as expected with such sources agreeing, and how often there was one.
    patterns: Vec<(u32, u32)>,
    /// What legs of such a length took on average, per feed: sixteenths of a second times 32, and how many there were.
    typical: Vec<u32>,
}

impl<'a> Known<'a> {
    fn new(net: &'a Net<'a>, c: &Timetable, departure_bits: u32, profile_bits: u32) -> Self {
        let positions = c.latitudes.iter().zip(&c.longitudes).map(|(&north, &east)| {
            let (north, east) = (f32::from_bits(north), f32::from_bits(east));
            let half = north * 0.017_453_293 * 0.5;
            let square = half * half;
            let sine = half * (1.0 - square / 6.0 + square * square / 120.0);
            (east * (1.0 - 2.0 * sine * sine) * 111.2, north * 111.2)
        }).collect();
        let mut size = zeros(c.latitudes.len());
        for &stop in net.sequences.iter().flatten() { size[stop as usize] += 1; }
        for size in &mut size { *size = (*size + 1).ilog2(); }
        let legs = net.ends.len();
        let mut begins = zeros(legs);
        for sequence in 0..net.sequences.len() {
            if let Some(&leg) = net.legs_of(sequence as u32).first() { begins[leg as usize] = 1; }
        }
        Known {
            net, trips: Vec::new(), offsets: Vec::new(), starts: vec![0], by_times: zeros(1 << profile_bits),
            departures: zeros(1 << departure_bits), noted: 0, coded: vec![(0, 0); net.sequences.len()],
            last_run: zeros(legs), run_before: zeros(net.legs.len()),
            last_left: zeros(c.latitudes.len()), left_before: zeros(net.legs.len()), sequence_at: zeros(net.legs.len()),
            lasts: vec![Lasts([0; 8]); net.place_count], of_leg: zeros(legs), before_leg: zeros(legs),
            leaving: vec![Vec::new(); legs], begins, positions, size,
            patterns: vec![(4, 5); 1 << PATTERN_BITS], typical: zeros(256 * LENGTHS),
        }
    }

    fn profile(&self, profile: u32) -> &[i32] {
        &self.offsets[self.starts[profile as usize]..self.starts[profile as usize + 1]]
    }

    /// The number of a profile, new or known.
    fn number(&mut self, offsets: &[i32]) -> u32 {
        let hashed = offsets.iter().fold(0, |hashed, &time| hash(hashed, time as u32));
        let mut slot = hashed as usize % self.by_times.len();
        while self.by_times[slot] != 0 {
            let number = self.by_times[slot] - 1;
            if self.profile(number) == offsets { return number; }
            slot = (slot + 1) % self.by_times.len();
        }
        assert!(self.starts.len() < self.by_times.len(), "The packed file is damaged");
        self.offsets.extend_from_slice(offsets);
        self.starts.push(self.offsets.len());
        self.by_times[slot] = self.starts.len() as u32 - 1;
        self.starts.len() as u32 - 2
    }

    /// The trip that runs a leg from this time on and its stop there, or where to note one.
    fn departure(&self, leg: u32, time: i32) -> Result<Train, u32> {
        let hashed = hash(leg, time as u32);
        let mut slot = hashed as usize >> 8 & (self.departures.len() - 1);
        while self.departures[slot] != 0 {
            if self.departures[slot] >> 20 == hashed >> 20 {
                let number = (self.departures[slot] & 0xf_ffff) - 1;
                let trip = self.trips[number as usize];
                let offsets = self.profile(trip.profile);
                let legs = self.net.legs_of(trip.sequence);
                let stop = (0..legs.len()).find(|&i| legs[i] == leg && trip.base + offsets[2 * i + 1] == time);
                if let Some(stop) = stop { return Ok(Train { trip: number, stop }); }
            }
            slot = (slot + 1) % self.departures.len();
        }
        Err(slot as u32)
    }

    /// Notes a trip that is coded.
    fn add(&mut self, base: i32, offsets: &[i32], sequence: u32, slots: &[u32]) -> u32 {
        let profile = self.number(offsets);
        let number = self.trips.len() as u32;
        self.trips.push(Trip { base, profile, sequence });
        for (i, &leg) in self.net.legs_of(sequence).iter().enumerate() {
            let time = base + offsets[2 * i + 1];
            if self.begins[leg as usize] == 1 { self.leaving[leg as usize].push(time as u64); }
            let mut slot = slots[i] as usize;
            if slot == KNOWN { continue; }
            self.noted += 1;
            assert!(self.noted < self.departures.len(), "The packed file is damaged");
            // Another leg of this trip may have come to stand there
            while self.departures[slot] != 0 { slot = (slot + 1) % self.departures.len(); }
            self.departures[slot] = hash(leg, time as u32) >> 20 << 20 | (number + 1);
        }
        profile
    }

    /// What was seen last at a place: at the same minute of the hour, after the same times (about six legs, three),
    /// about the same time of the day, and at last.
    fn recall(&self, place: u32, time: i32, orders: [u32; 2]) -> [Pair; KEYS] {
        let mut found = [NO_PAIR; KEYS];
        let own = moment(time, orders);
        let mut nearest = 6;
        for (i, &kept) in self.lasts[place as usize].0.iter().enumerate() {
            if kept == 0 { break; }
            let pair = || unpacked((kept >> 40) as u32);
            let other = kept ^ own;
            if other >> 31 & 0x1ff == 0 && found[0].0 == NO_TIME { found[0] = pair(); }
            if other & 0x7ff == 0 && found[1].0 == NO_TIME { found[1] = pair(); }
            if other >> 11 & 0x3ff == 0 && found[2].0 == NO_TIME { found[2] = pair(); }
            let apart = (kept >> 21 & 0x3ff).abs_diff(own >> 21 & 0x3ff);
            if apart < nearest { (nearest, found[3]) = (apart, pair()); }
            if i == 0 { found[4] = pair(); }
        }
        found
    }

    fn remember(&mut self, place: u32, time: i32, orders: [u32; 2], took: Pair) {
        let pair = packed(took);
        if pair == 0 { return; }
        let new = u64::from(pair) << 40 | moment(time, orders);
        let kept = &mut self.lasts[place as usize].0;
        let same = kept.iter().position(|&kept| (kept ^ new) >> 31 == 0 || kept == 0).unwrap_or(kept.len() - 1);
        kept.copy_within(0..same, 1);
        kept[0] = new;
    }

    /// Notes that a sequence's trips are coded, those from the first one on.
    fn told(&mut self, sequence: u32, first: u32) {
        self.coded[sequence as usize] = (first, self.trips.len() as u32);
        let net = self.net;
        for i in net.starts[sequence as usize]..net.starts[sequence as usize + 1] {
            let leg = net.legs[i] as usize;
            let from = net.ends[leg].0 as usize;
            self.sequence_at[i] = sequence;
            self.run_before[i] = std::mem::replace(&mut self.last_run[leg], i as u32 + 1);
            self.left_before[i] = std::mem::replace(&mut self.last_left[from], i as u32 + 1);
        }
    }

    /// All profiles as the columns have them.
    fn profiles(&self) -> Vec<Vec<i32>> {
        (0..self.starts.len() - 1).map(|profile| {
            let mut before = 0;
            let mut times: Vec<i32> = self.profile(profile as u32).iter()
                .map(|&at| { let time = at - before; before = at; time }).collect();
            times[0] = NO_TIME;
            *times.last_mut().unwrap() = NO_TIME;
            times
        }).collect()
    }

    fn count(&mut self, pattern: usize, hit: bool) {
        let (hits, all) = &mut self.patterns[pattern];
        *hits += u32::from(hit);
        *all += 1;
        if *all > 1000 { (*hits, *all) = (*hits / 2, *all / 2); }
    }

    /// Which length a leg has, in eighths of a power of 2.
    fn length(&self, leg: (u32, u32)) -> usize {
        let (a, b) = (self.positions[leg.0 as usize], self.positions[leg.1 as usize]);
        let (east, north) = (a.0 - b.0, a.1 - b.1);
        let length = (((east * east + north * north).sqrt() * 32.0) as u32).clamp(8, 1 << 19);
        let whole = length.ilog2();
        ((whole - 3) * 8 + (length >> (whole - 3) & 7)) as usize
    }

    /// The seconds such a leg takes a train of this feed.
    fn typical(&self, feed: u32, length: usize) -> f32 {
        let kept = self.typical[(feed as usize & 0xff) * LENGTHS + length];
        if kept > 0 { return (kept >> 5) as f32 / 16.0; }
        // 60 km/h and a minute for stopping
        60.0 + ((8 + (length & 7)) << (length >> 3)) as f32 / 32.0 * 60.0
    }

    fn took(&mut self, feed: u32, length: usize, run: i32) {
        let kept = &mut self.typical[(feed as usize & 0xff) * LENGTHS + length];
        let count = (*kept & 31).min(29) + 1;
        let mean = (*kept >> 5) as i32;
        *kept = ((mean + (run.clamp(0, 1 << 20) * 16 - mean) / count as i32) as u32) << 5 | count;
    }

    /// How long a train runs from one station to the other that stops in between, without the time it stands, and how
    /// often it stops. Either way.
    fn via(&self, from: u32, to: u32) -> Option<(i32, u32)> {
        let mut best: Option<(i32, u32)> = None;
        for (from, to) in [(from, to), (to, from)] {
            let mut place = self.last_left[from as usize] as usize;
            for _ in 0..80 {
                if place == 0 { break; }
                let sequence = self.sequence_at[place - 1];
                let at = place - 1 - self.net.starts[sequence as usize];
                place = self.left_before[place - 1] as usize;
                let most = best.map_or(12, |(_, between)| between as usize);
                let stops = &self.net.sequences[sequence as usize][at + 1..];
                let Some(between) = stops.iter().take(most).position(|&stop| stop == to) else { continue };
                if between == 0 { continue; }
                let its = self.profile(self.trips[self.coded[sequence as usize].0 as usize].profile);
                let run = (at + 1..at + between + 2).map(|i| its[2 * i] - its[2 * i - 1]).sum();
                best = Some((run, between as u32));
            }
        }
        best
    }
}

/// When a trip ran a leg, as [`Lasts`] keeps it: 9 bits of the hour in steps of 10 s, 10 of the day in steps of
/// 256 s, 10 and 11 of what it took before.
fn moment(time: i32, orders: [u32; 2]) -> u64 {
    ((time.rem_euclid(HOUR) / 10) as u64) << 31 | ((time / 256).clamp(0, 1023) as u64) << 21
        | u64::from(orders[1] >> 22) << 11 | u64::from(orders[0] >> 21)
}

/// The hashes of the last legs' times after another one.
fn orders_after(orders: [u32; 2], took: Pair) -> [u32; 2] {
    let folded = (took.0 as u32).wrapping_mul(0x85EB_CA6B) ^ (took.1 as u32).wrapping_mul(0x27D4_EB2F);
    [orders[0].wrapping_mul(0x9E37_79B1 << 5) ^ folded, orders[1].wrapping_mul(0x9E37_79B1 << 10) ^ folded]
}

// Trips are numbered in 20 bits, so no table needs more
const MOST_TABLE_BITS: u32 = 22;

/// How large a table for so many is, as a power of 2.
fn table_bits<B: Bits>(m: &mut Model<B>, count: usize) -> u32 {
    let bits = m.symbol(MORE, (count + count / 4 + 2).next_power_of_two().ilog2(), 5, &[9], 9);
    assert!(bits <= MOST_TABLE_BITS, "The packed file is damaged");
    bits
}

/// Feed by feed, the longest sequences first: they tell most about the others.
fn coding_order(sequences: &[Vec<u32>], feeds: &[u16]) -> Vec<u32> {
    let mut keys: Vec<u64> = (0..sequences.len()).map(|s| {
        u64::from(feeds[s]) << 48 | (0xffff - sequences[s].len().min(0xffff) as u64) << 32 | s as u64
    }).collect();
    sort(&mut keys);
    keys.into_iter().map(|key| key as u32).collect()
}

/// Trips come grouped by sequence, in the sequences' order (`Timetable::packed_order`).
pub fn code<B: Bits>(m: &mut Model<B>, c: &mut Timetable) {
    let sequences = std::mem::take(&mut c.sequences);
    let mut group = vec![0usize; sequences.len() + 1];
    for &sequence in &c.trip_sequence { group[sequence as usize + 1] += 1; }
    for i in 0..sequences.len() { group[i + 1] += group[i]; }

    let feeds = std::mem::take(&mut c.sequence_feed);
    let units = units(m, c, &feeds);
    let order = coding_order(&sequences, &feeds);
    let net = Net::new(&sequences);
    // Tables with some room beside what they hold
    let departure_bits = table_bits(m, if B::UNPACKS { 0 } else { departures(c, &net) });
    let profile_bits = table_bits(m, c.profiles.len());
    let mut known = Known::new(&net, c, departure_bits, profile_bits);
    for &sequence in &order {
        let feed = u32::from(feeds[sequence as usize]);
        let first = known.trips.len() as u32;
        let from = group[sequence as usize];
        let count = group[sequence as usize + 1] - from;
        let mut trips = Trips::new(&net, sequence, feed, units[feed as usize], &known);
        let mut leaving = net.legs_of(sequence).first()
            .map_or(Vec::new(), |&leg| std::mem::take(&mut known.leaving[leg as usize]));
        sort(&mut leaving);
        leaving.dedup();
        for i in 0.. {
            let Some(base) = trips.base(m, (i < count).then(|| c.trip_base[from + i]), &leaving) else { break };
            if !B::UNPACKS { trips.true_times(&c.profiles[c.trip_profile[from + i] as usize]); }
            trips.times(m, base, &mut known);
            let profile = known.add(base, &trips.offsets, sequence, &trips.slots);
            trips.used(profile);
            trips.bases.push(base);
        }
        if let Some(&leg) = net.legs_of(sequence).first() { known.leaving[leg as usize].append(&mut leaving); }
        known.told(sequence, first);
    }
    if B::UNPACKS { fill(c, &known); }
    c.sequences = sequences;
    c.sequence_feed = feeds;
}

/// How many different departures there are: a leg and a time. For the packer, which also checks here what the unpacker
/// takes for granted.
fn departures(c: &Timetable, net: &Net) -> usize {
    assert!(c.trip_sequence.len().max(net.ends.len()) < 1 << NUMBER_BITS && net.legs.len() < 1 << PLACE_BITS);
    let mut keys = Vec::new();
    for (trip, &sequence) in c.trip_sequence.iter().enumerate() {
        let (base, times) = (c.trip_base[trip], &c.profiles[c.trip_profile[trip] as usize]);
        let inside = 1..times.len() - 1;
        let before = trip.checked_sub(1).map_or((0, 0), |before| (c.trip_sequence[before], c.trip_base[before]));
        assert!((0..64 * HOUR).contains(&base), "a trip starts within 64 hours");
        assert!(before <= (sequence, base), "trips are sorted by sequence and first time");
        assert!(times[1] == 0 && times.iter().enumerate().all(|(i, &time)| (time == NO_TIME) != inside.contains(&i)));
        add_departures(&mut keys, net, sequence, base, times);
    }
    sort(&mut keys);
    keys.dedup();
    keys.len()
}

fn add_departures(keys: &mut Vec<u64>, net: &Net, sequence: u32, base: i32, times: &[i32]) {
    let mut time = base;
    for (i, &leg) in net.legs_of(sequence).iter().enumerate() {
        time += if i > 0 { times[2 * i] + times[2 * i + 1] } else { 0 };
        keys.push(u64::from(leg) << 32 | time as u64);
    }
}

/// Puts the trips in the file's order, their profiles numbered as first used.
fn fill(c: &mut Timetable, known: &Known) {
    let mut numbers = vec![NONE; known.starts.len() - 1];
    let mut profiles = known.profiles();
    for (sequence, &(from, to)) in known.coded.iter().enumerate() {
        for trip in &known.trips[from as usize..to as usize] {
            let number = &mut numbers[trip.profile as usize];
            if *number == NONE {
                *number = c.profiles.len() as u32;
                c.profiles.push(std::mem::take(&mut profiles[trip.profile as usize]));
            }
            c.trip_sequence.push(sequence as u32);
            c.trip_base.push(trip.base);
            c.trip_profile.push(*number);
        }
    }
}

/// Each feed's unit for times that are no whole minutes, seconds: the largest that fits nearly all.
fn units<B: Bits>(m: &mut Model<B>, c: &Timetable, feeds: &[u16]) -> Vec<i32> {
    // 60: no other times than whole minutes
    const UNITS: [i32; 8] = [60, 30, 20, 15, 10, 6, 5, 1];
    let mut fits = vec![[0u32; UNITS.len()]; feeds.iter().max().map_or(0, |&feed| feed as usize + 1)];
    let mut met = vec![false; if B::UNPACKS { 0 } else { c.profiles.len() }];
    for (trip, &sequence) in c.trip_sequence.iter().enumerate() {
        let profile = c.trip_profile[trip] as usize;
        let times: &[i32] = if std::mem::replace(&mut met[profile], true) { &[] } else { &c.profiles[profile] };
        let fits = &mut fits[feeds[sequence as usize] as usize];
        for &time in times.iter().chain([&c.trip_base[trip]]).filter(|&&time| time != NO_TIME && time % 60 != 0) {
            for (count, unit) in fits.iter_mut().zip(UNITS) { *count += u32::from(time % unit == 0); }
        }
    }
    fits.iter().map(|fits| {
        let all = fits[UNITS.len() - 1];
        let which = fits.iter().position(|&count| count * 20 >= all * 19 && (count > 0 || all == 0)).unwrap_or(0);
        UNITS[m.symbol(RUN_NEW, which as u32, 3, &[9], 9) as usize]
    }).collect()
}

/// Where a departure is noted that is noted already.
const KNOWN: usize = u32::MAX as usize;

/// The train that runs as this one does right now: its trip and its stop where this one is.
#[derive(Clone, Copy)]
struct Train {
    trip: u32,
    stop: usize,
}

/// Another sequence that goes the same way from one stop on until another.
#[derive(Clone, Copy)]
struct Cover {
    from: usize,
    until: usize,
    sequence: u32,
    stop: usize,
}

/// The trip of such a sequence that ran at the nearest time.
#[derive(Clone, Copy)]
struct Like {
    until: usize,
    trip: u32,
    stop: usize,
}

/// The arrivals and departures after the first time.
fn offsets_of(profile: &[i32], offsets: &mut Vec<i32>) {
    let mut at = 0;
    offsets.clear();
    offsets.extend(profile.iter().map(|&time| { if time != NO_TIME { at += time; } at }));
}

/// How far a trip's times are told, and what is needed to go on.
#[derive(Clone, Copy)]
struct Walk {
    stop: usize,
    /// The departure there, after the first time.
    at: i32,
    train: Option<Train>,
    like: Option<Like>,
    /// Which of the recent profiles is most like this trip.
    similar: usize,
    before: Pair,
    /// Whether it began when the last trip did and ran like that one so far: then it takes no less now, as such trips
    /// are sorted by their times.
    tied: bool,
    /// Hashes of about the last 6 and the last 3 legs' times.
    orders: [u32; 2],
    /// Whether the last legs took something else than expected, a bit each.
    history: u32,
    /// How much longer than usual its new legs took.
    pace: f32,
}

// What says how long the next leg takes: the train that left at the same minute, the most similar recent profile, the
// trip of another sequence, and what was seen last at the place
const TRAIN: usize = 0;
const SIMILAR: usize = 1;
const LIKE: usize = 2;
const KEYS: usize = 5;
const SOURCES: usize = KEYS + 3;
const WEIGHTS: [u32; SOURCES] = [9, 8, 6, 5, 5, 4, 3, 2];
/// So many guesses are asked for one after the other: the rest costs as much as a time told anew.
const MOST_ASKED: usize = 2;
const PATTERN_BITS: u32 = 14;
/// How often a pattern must have been right to be sure of the next leg.
const SURE_PERCENT: u32 = 97;

/// What is expected of the next leg.
#[derive(Clone, Copy)]
struct Guess {
    pairs: [Pair; SOURCES],
    expected: Pair,
    /// Which sources say so, and which say nothing.
    votes: u32,
    missing: u32,
    train: Option<Train>,
    /// Else where to note this departure.
    slot: u32,
    like: Option<Like>,
}

impl Guess {
    /// Which sources agree, by number, and whether the last two legs were as expected.
    fn pattern(&self, w: &Walk) -> usize {
        (hash(self.votes | self.missing << SOURCES, u32::from(w.history & 3 == 0)) >> (32 - PATTERN_BITS)) as usize
    }

    /// Whether to tell the leg together with those beside it: where so much agreed before, it nearly always was so.
    fn sure(&self, w: &Walk, known: &Known) -> bool {
        let (hits, all) = known.patterns[self.pattern(w)];
        self.votes != 0 && hits * 100 >= all * SURE_PERCENT
    }
}

/// Times to ask for, each once, and who says so.
#[derive(Default)]
struct Asks {
    times: [i32; 24],
    votes: [u32; 24],
    count: usize,
    /// What it is at least, seconds.
    least: i32,
}

impl Asks {
    fn from(least: i32) -> Self {
        Asks { least, ..Asks::default() }
    }

    #[inline(never)]
    fn add(&mut self, time: i32, source: usize) {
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
struct Hints {
    place: i32,
    state: i32,
    trust: i32,
    /// What else tells which of the times to ask for it is, and two that tell others.
    a: i32,
    b: i32,
    c: i32,
    likely: i32,
    before: Pair,
}

/// One sequence's trips.
struct Trips<'a> {
    stops: &'a [u32],
    legs: &'a [u32],
    places: &'a [u32],
    feed: u32,
    unit: i32,
    covers: Vec<Cover>,
    /// The profiles of its trips so far, the last one first, and the trips' first times.
    recent: Vec<u32>,
    /// Which profile came after each of these the last time.
    after: Vec<u32>,
    bases: Vec<i32>,
    /// The trip being coded: per stop the arrival and the departure after the first time.
    offsets: Vec<i32>,
    truth: Vec<i32>,
    /// Per leg where to note its departure.
    slots: Vec<u32>,
    /// Whether the last trips ran wholly as expected, a bit each.
    whole: u32,
    path: Vec<(Walk, Guess)>,
}

impl<'a> Trips<'a> {
    fn new(net: &'a Net<'a>, sequence: u32, feed: u32, unit: i32, known: &Known) -> Self {
        let stops = &net.sequences[sequence as usize][..];
        let legs = net.legs_of(sequence);
        Trips {
            stops, legs, places: net.places_of(sequence), feed, unit, covers: covers(net, legs, known),
            recent: Vec::new(), after: Vec::new(), bases: Vec::new(), offsets: vec![0; 2 * stops.len()],
            truth: Vec::new(), slots: zeros(legs.len()), whole: 0, path: Vec::new(),
        }
    }

    /// Keeps the profile of a trip that is coded.
    fn used(&mut self, profile: u32) {
        if let Some(after) = self.after.first_mut() { *after = profile; }
        let known = self.recent.iter().position(|&other| other == profile);
        if let Some(i) = known { self.recent.remove(i); }
        let after = known.map_or(NONE, |i| self.after.remove(i));
        self.recent.insert(0, profile);
        self.after.insert(0, after);
        self.recent.truncate(RECENT);
        self.after.truncate(RECENT);
    }

    fn true_times(&mut self, profile: &[i32]) {
        offsets_of(profile, &mut self.truth);
    }

    /// The next trip's first time, or none after the last one.
    fn base<B: Bits>(&mut self, m: &mut Model<B>, base: Option<i32>, leaving: &[u64]) -> Option<i32> {
        let i = self.bases.len();
        let before = self.bases.last().copied().unwrap_or(-1);
        let gap = if i > 1 { before - self.bases[i - 2] } else { -1 };
        let gap2 = if i > 2 { self.bases[i - 2] - self.bases[i - 3] } else { -1 };
        let feed = self.feed as i32;
        let hour = before / HOUR;
        // The next departures of other trains the same way
        let next = leaving.partition_point(|&time| time as i32 <= before);
        if i > 0 {
            let few = i.min(5) as i32;
            let rows = [[hour, 0, 0, 0], [few, gap, 0, 0], [hour, gap, 0, 0]];
            if !ask(m, MORE, 1 + i.min(20) as u32, base.is_some(), &rows, i.min(20) as u32) { return None; }
        }
        let base = base.unwrap_or(0);
        if i > 0 {
            let in_an_hour = self.bases.iter().rev().take_while(|&&time| time > before - HOUR).last();
            let hourly = in_an_hour.map_or(NO_TIME, |&time| time + HOUR);
            let known = |n: usize| leaving.get(next + n).map_or(NO_TIME, |&time| time as i32);
            let mut asks = Asks::from(0);
            let times = [before, hourly, before + gap.max(0), before + gap2.max(0), known(0), known(1), known(2),
                before + HOUR / 2, before + 2 * HOUR, known(3)];
            for (source, time) in times.into_iter().enumerate() { asks.add(time.saturating_sub(before), source); }
            let few = i.min(5) as i32;
            let whole = (self.whole & 3) as i32;
            for asked in 0..asks.count.min(2 * MOST_ASKED) {
                let (after, votes) = (asks.times[asked], asks.votes[asked] as i32);
                let guess = before + after;
                let at = leaving[next..].partition_point(|&time| (time as i32) < guess);
                let is_known = i32::from(leaving.get(next + at) == Some(&(guess as u64)));
                let rank = votes.trailing_zeros();
                let rows = [[at.min(9) as i32, is_known, rank as i32, 0], [votes, whole, few, 0],
                    [feed, after, hour, 0], [gap, gap2, after, 0]];
                let choice = (votes & 0x7f | is_known << 7) as u32;
                if ask(m, BASE, 1 + rank, guess == base, &rows, choice) { return Some(guess); }
            }
        }
        Some(self.new_base(m, base, before, gap, leaving))
    }

    /// A first time by its digits, where the departures of other trains tell how likely each half is.
    fn new_base<B: Bits>(&self, m: &mut Model<B>, base: i32, before: i32, gap: i32, leaving: &[u64]) -> i32 {
        let i = self.bases.len();
        let place = self.legs.first().copied().unwrap_or(NONE) as i32;
        let few = |count: usize| count.min(3) + usize::from(count > 7) + usize::from(count > 20);
        let mut of_hour = [0u32; 61];
        for &time in leaving.iter().take(200) { of_hour[(time / 60 % 60) as usize + 1] += 1; }
        for minute in 0..60 { of_hour[minute + 1] += of_hour[minute]; }
        let mut start = 0; // of the span it is in, seconds
        let mut units = [(base / HOUR, HOUR), (base / 60 % 60, 60)].into_iter();
        if i > 0 {
            // The hour by how many it is after the last trip's
            units.next();
            start = before / HOUR * HOUR;
            loop {
                let from = leaving.partition_point(|&other| (other as i32) <= before.max(start - 1));
                let others = leaving.partition_point(|&other| (other as i32) < start + HOUR) - from;
                let passed = (start - before / HOUR * HOUR) / HOUR;
                let others = few(others) as i32;
                let rows = [[before / 60 % 60, 0, 0, passed], [others, leaving.is_empty().into(), 0, passed],
                    [start, 0, 0, 0], [gap / 600, 0, 0, passed]];
                if ask(m, BASE_NEW, passed.min(20) as u32, base < start + HOUR, &rows, others as u32) { break; }
                start += HOUR;
            }
        }
        for (part, unit) in units {
            let mut read = 1u32;
            let mut from = 0;
            for digit in [32, 16, 8, 4, 2, 1] {
                let middle = start + (from + digit) * unit;
                let end = start + if unit == 60 { (from + 2 * digit).min(60) } else { from + 2 * digit } * unit;
                let place_of = |time: i32| leaving.partition_point(|&other| (other as i32) < time.max(before + 1));
                let at = place_of(middle);
                let (low, high) = (few(at - place_of(start + from * unit)), few(place_of(end) - at));
                let hourly = if unit == 60 {
                    let of = |minute: i32| of_hour[minute.min(60) as usize];
                    let at = of(from + digit);
                    few((at - of(from)) as usize) * 6 + few((of(from + 2 * digit) - at) as usize)
                } else { 0 };
                let bit = if middle <= before { 1 } else if unit == 60 && from + digit > 59 { 0 } else {
                    let is_minute = i32::from(unit == 60);
                    let (low, high, node) = (low as i32, high as i32, read as i32 + 64 * is_minute);
                    let rows = [[low, high, 0, node], [low * 6 + high, hourly as i32, digit, unit],
                        [before / unit % 60, i32::from(i > 0), 0, node], [place, 0, 0, node]];
                    let node = 21 + read.ilog2() as i32 + 6 * is_minute;
                    let choice = low * 6 + high + 128 - 64 * is_minute;
                    ask(m, BASE_NEW, node as u32, part & digit != 0, &rows, choice as u32).into()
                };
                read = read << 1 | bit;
                from += digit * bit as i32;
            }
            start += from * unit;
        }
        if self.unit == 60 { return start; }
        let rows = [[1, 0, 0, 0], [1, self.feed as i32, 0, 0], [place, 0, 0, 0], [before % 60, i32::from(i > 0), 0, 0]];
        start + number(m, BASE_NEW, base % 60, &rows, 255)
    }

    /// The trip of another sequence that goes the same way from here on, at the nearest time.
    fn like(&self, stop: usize, time: i32, known: &Known) -> Option<Like> {
        let cover = self.covers.iter().find(|cover| (cover.from..cover.until).contains(&stop))?;
        let its_stop = cover.stop + stop - cover.from;
        let (from, to) = known.coded[cover.sequence as usize];
        let trips = &known.trips[from as usize..to as usize];
        let leaves = |trip: &Trip| trip.base + known.profile(trip.profile)[2 * its_stop + 1];
        let middle = trips.partition_point(|trip| leaves(trip) < time);
        let best = (middle.saturating_sub(1)..(middle + 1).min(trips.len()))
            .min_by_key(|&i| (leaves(&trips[i]) - time).abs())?;
        Some(Like { until: cover.until, trip: from + best as u32, stop: its_stop })
    }

    /// What the next leg takes, by all that is known.
    fn guess(&self, w: &Walk, base: i32, known: &Known) -> Guess {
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
        let like = match w.like {
            Some(like) if w.stop < like.until => Some(like),
            _ => self.like(w.stop, time, known),
        };
        if let Some(like) = like {
            let its = known.trips[like.trip as usize];
            let offsets = known.profile(its.profile);
            pairs[LIKE] = pair_of(offsets, like.stop);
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
        Guess { pairs, expected, votes: best.2, missing, train, slot, like }
    }

    /// The state after a leg.
    fn walk(&self, w: &Walk, guess: &Guess, took: Pair, known: &Known) -> Walk {
        let as_train = guess.pairs[TRAIN] == took;
        let mut next = Walk {
            stop: w.stop + 1,
            at: w.at + took.0 + took.1,
            train: guess.train.filter(|_| as_train).map(|train| Train { stop: train.stop + 1, ..train }),
            like: guess.like.map(|like| Like { stop: like.stop + 1, ..like }),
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
    fn most_similar(&self, stop: usize, known: &Known) -> usize {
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
    fn least(&self, w: &Walk, known: &Known) -> Pair {
        if !w.tied { return NO_PAIR; }
        let its = known.profile(self.recent[0]);
        let i = 2 * w.stop + 2;
        (its[i] - its[i - 1], its[i + 1] - its[i])
    }

    fn true_pair(&self, stop: usize) -> Pair {
        (self.truth[2 * stop + 2] - self.truth[2 * stop + 1], self.truth[2 * stop + 3] - self.truth[2 * stop + 2])
    }

    fn set(&mut self, w: &Walk, took: Pair) {
        self.offsets[2 * w.stop + 2] = w.at + took.0;
        self.offsets[2 * w.stop + 3] = w.at + took.0 + took.1;
    }

    /// The trip's times, into `offsets`.
    fn times<B: Bits>(&mut self, m: &mut Model<B>, base: i32, known: &mut Known) {
        let last = self.legs.len();
        // Like the trip that came after such a one as the last one, else like that one
        let similar = self.recent.iter().position(|profile| Some(profile) == self.after.first()).unwrap_or(0);
        let mut w = Walk {
            stop: 0, at: 0, train: None, like: None, similar, before: NO_PAIR,
            tied: self.bases.last() == Some(&base), orders: [0; 2], history: 0, pace: 1.0,
        };
        let turns = similar > 0;
        let mut path = std::mem::take(&mut self.path);
        let mut missed = 0;
        while w.stop < last {
            // As far as all agree, in one decision
            path.clear();
            let mut to = w;
            let mut sources = 0;
            let mut hits = true;
            let mut guess = self.guess(&to, base, known);
            while guess.sure(&to, known) {
                path.push((to, guess));
                if !B::UNPACKS && hits { hits = self.true_pair(to.stop) == guess.expected; }
                self.set(&to, guess.expected);
                sources |= !guess.missing & 3;
                self.slots[to.stop] = guess.slot;
                to = self.walk(&to, &guess, guess.expected, known);
                if to.stop == last { break; }
                guess = self.guess(&to, base, known);
            }
            let mut failed = false;
            if !path.is_empty() {
                failed = !self.all(m, &path, to.stop, hits, sources | u32::from(turns) << 9, missed);
                if failed {
                    (w, guess) = path[self.first_miss(m, &path, sources)];
                    missed = (missed + 1).min(3);
                } else {
                    for (w, guess) in &path { known.count(guess.pattern(w), true); }
                    w = to;
                }
                if w.stop == last { break; }
            }
            // A leg by itself
            let truth = if B::UNPACKS { NO_PAIR } else { self.true_pair(w.stop) };
            let took = self.leg(m, truth, &w, &guess, failed, known);
            if took != guess.expected { missed = (missed + 1).min(3); }
            self.set(&w, took);
            self.slots[w.stop] = guess.slot;
            self.note(&mut w, base, &guess, took, known);
            w = self.walk(&w, &guess, took, known);
        }
        self.path = path;
        self.whole = self.whole << 1 | u32::from(missed > 0);
    }

    /// Keeps what a leg told by itself took.
    fn note(&self, w: &mut Walk, base: i32, guess: &Guess, took: Pair, known: &mut Known) {
        let pattern = guess.pattern(w);
        known.count(pattern, took == guess.expected);
        let leg = self.legs[w.stop] as usize;
        let ends = known.net.ends[leg];
        if guess.missing >> (SOURCES - 1) & 1 == 1 {
            let length = known.length(ends);
            let typical = known.typical(self.feed, length);
            w.pace += ((took.0 as f32 + 20.0) / (typical + 20.0) - w.pace).clamp(-1.0, 1.0) * 0.3;
            known.took(self.feed, length, took.0);
        }
        known.remember(self.places[w.stop], base + w.at, w.orders, took);
        known.of_leg[leg] = packed(took);
        if let Some(&next) = self.legs.get(w.stop + 1) {
            known.before_leg[next as usize] = took.1.max(0) as u32 + 1;
        }
    }

    /// Whether the trip runs as expected on all legs of the path.
    fn all<B: Bits>(&self, m: &mut Model<B>, path: &[(Walk, Guess)], to: usize, hits: bool, sources: u32,
                    missed: u32) -> bool {
        let from = path[0].0.stop;
        let ends = to == self.legs.len();
        let length = (path.len() as u32).ilog2();
        let tied = u32::from(path[0].0.tied);
        let few = (sources | missed << 2 | tied << 4 | length.min(7) << 5 | u32::from(ends) << 8) as i32;
        let rows = [[self.feed as i32, few & !12, 0, 0], [few & 0x31f, self.whole as i32 & 7, 0, 0],
            [self.stops[from] as i32, self.stops[to] as i32, self.stops.len() as i32, 0]];
        ask(m, ALL, 1 + u32::from(ends), hits, &rows, few as u32)
    }

    /// Which leg of the path is the first one that is not as expected, by halves.
    fn first_miss<B: Bits>(&self, m: &mut Model<B>, path: &[(Walk, Guess)], sources: u32) -> usize {
        let (mut from, mut to) = (0, path.len());
        let misses = |(w, guess): &(Walk, Guess)| self.true_pair(w.stop) != guess.expected;
        let first = if B::UNPACKS { 0 } else { path.iter().position(misses).unwrap_or(0) };
        while to - from > 1 {
            let middle = (from + to) / 2;
            let length = (to - from) as i32;
            let rows = [[length, 0, 0, 0], [self.places[path[from].0.stop] as i32, length, 0, 0],
                [i32::from(from == 0), i32::from(to == path.len()), length, 0]];
            let later = ask(m, ALL, 3 + length.min(20) as u32, first >= middle, &rows, sources);
            if later { from = middle } else { to = middle }
        }
        from
    }

    /// What one leg takes. failed: whether it is known to be another than expected.
    #[allow(clippy::too_many_arguments)]
    fn leg<B: Bits>(&self, m: &mut Model<B>, truth: Pair, w: &Walk, guess: &Guess, failed: bool,
                    known: &Known) -> Pair {
        let leg = self.legs[w.stop];
        let next = self.legs.get(w.stop + 1).copied();
        let (from, to) = known.net.ends[leg as usize];
        let place = self.places[w.stop];
        let Guess { pairs, expected, votes, .. } = guess;
        let (expected, votes) = (*expected, *votes);
        if expected.0 != NO_TIME && !failed {
            let (run, dwell) = expected;
            let (rest, minutes) = (dwell | run % 60 << 16, run / 60);
            let (place, votes) = (place as i32, votes as i32);
            let rows = [
                [0, 0, rest, minutes],
                [votes, guess.missing as i32, 0, w.tied.into()],
                [place, votes, 0, w.tied.into()],
                [place, context!(w.before.0, w.before.1) as i32, rest, minutes],
            ];
            if ask(m, LEG, 1 + u32::from(w.tied), truth == expected, &rows, votes as u32) { return expected; }
        }
        let least = self.least(w, known);
        let run = self.run(m, truth.0, w, guess, failed, known, least.0);
        let Some(next) = next else { return (run, 0) };
        let same_run = run == expected.0;
        let mut asks = Asks::from(if run == least.0 { least.1 } else { NO_TIME });
        asks.add(expected.1, 0);
        for wanted in [true, false] {
            for (i, pair) in pairs.iter().enumerate().filter(|(_, pair)| (pair.0 == run) == wanted) {
                asks.add(pair.1, if wanted { 1 } else { 2 } + usize::from(i > LIKE) * 2);
            }
        }
        asks.add(known.before_leg[next as usize] as i32 - 1, 5);
        // As much later as before than the trip it follows
        let its = pairs[if self.recent.is_empty() { LIKE } else { SIMILAR }];
        if its.0 != NO_TIME && its.1 != NO_TIME { asks.add(its.0 + its.1 - run, 6); }
        let off = if expected.0 == NO_TIME { 1000 } else { (run - expected.0).clamp(-600, 600) };
        let (size, size_before) = (known.size[to as usize], known.size[from as usize]);
        let hints = Hints {
            place: next as i32, state: context!(run, w.before.1) as i32, trust: context!(off, votes & 7) as i32,
            a: 0, b: context!(self.feed, size, size_before, w.before.1) as i32, c: context!(to) as i32,
            likely: 0, before: (run, w.before.1),
        };
        (run, self.time(m, DWELL, truth.1, &asks, same_run, &hints))
    }

    #[allow(clippy::too_many_arguments)]
    fn run<B: Bits>(&self, m: &mut Model<B>, truth: i32, w: &Walk, guess: &Guess, failed: bool,
                    known: &Known, least: i32) -> i32 {
        let leg = self.legs[w.stop];
        let (from, to) = known.net.ends[leg as usize];
        let ends = w.stop + 1 == self.legs.len();
        let Guess { pairs, expected, votes, .. } = guess;
        let mut asks = Asks::from(least);
        asks.add(expected.0, 0);
        for (i, pair) in pairs.iter().enumerate() { asks.add(pair.0, 1 + i); }
        let short = unpacked(known.of_leg[leg as usize]).0;
        let back = known.net.back[leg as usize];
        let back = if back == NONE { NO_TIME } else { unpacked(known.of_leg[back as usize]).0 };
        asks.add(short, 9);
        let typical = known.typical(self.feed, known.length((from, to)));
        let via = if expected.0 == NO_TIME { known.via(from, to) } else { None };
        let likely = via.map_or(typical * w.pace, |(run, between)| (run - 45 * between as i32) as f32).max(60.0);
        let about = if likely < 600.0 { (likely / 20.0) as u32 } else { 30 + (likely / 60.0) as u32 };
        let near = |time: i32| if time == NO_TIME { -1 } else { time / 60 };
        let hints = Hints {
            place: self.places[w.stop] as i32, state: context!(w.before.0, w.before.1) as i32,
            trust: context!(votes & 7, w.history & 3, failed) as i32,
            a: context!(about, near(expected.0), near(back)) as i32,
            b: context!(near(short), near(back)) as i32, c: 0,
            likely: likely as i32, before: w.before,
        };
        self.time(m, RUN, truth, &asks, ends && expected.0 != NO_TIME, &hints)
    }

    /// A time: one of those to ask for, or another. not_first: whether the first one is known to be wrong.
    #[allow(clippy::too_many_arguments)]
    fn time<B: Bits>(&self, m: &mut Model<B>, kind: usize, value: i32, asks: &Asks, not_first: bool,
                     hints: &Hints) -> i32 {
        let &Hints { place, state, trust, a, .. } = hints;
        let skipped = usize::from(not_first);
        let [first, second, third] = [asks.times[0], asks.times[1], asks.times[2]];
        for i in skipped..asks.count.min(MOST_ASKED + skipped) {
            let (guess, votes, asked) = (asks.times[i], asks.votes[i] as i32, i as i32);
            let (rest, minutes) = (guess.rem_euclid(60), guess.div_euclid(60) + 15);
            let from_first = guess - first;
            let rows = [
                [from_first, second - first, third - first, asked],
                [votes, trust, (asks.least >= 0).into(), asked],
                [a, 0, rest, minutes],
                [place, state, rest, minutes],
            ];
            let choice = votes as u32 & 0x7f | u32::from(not_first) << 7;
            if ask(m, kind, 1 + asked as u32, guess == value, &rows, choice) { return guess; }
        }
        self.new_time(m, kind + RUN_NEW - RUN, value, asks, hints)
    }

    /// A time that no guess gave: in whole minutes from what is likely, or in the feed's smaller unit.
    #[inline(never)]
    fn new_time<B: Bits>(&self, m: &mut Model<B>, kind: usize, value: i32, asks: &Asks, hints: &Hints) -> i32 {
        let &Hints { place, b, c, likely, before, .. } = hints;
        let feed = self.feed as i32;
        let asked = asks.count.min(5) as i32;
        let guess = if asks.count > 0 { asks.times[0] } else { NO_TIME };
        let guess2 = if asks.count > 1 { asks.times[1] } else { NO_TIME };
        let is_dwell = kind == DWELL_NEW;
        let whole = self.unit == 60 || ask(m, kind, 60, value % 60 == 0, &[[feed, 0, 0, 0],
            [feed, before.0 % 60, before.1 % 60, 0], [guess % 60, feed, 0, 0],
            [self.stops[0] as i32, self.stops.len() as i32, 0, 0]], 1);
        let from = if is_dwell { 0 } else if guess == NO_TIME { likely } else { guess };
        let step = if whole { 60 } else { 1 };
        let from = (from + step / 2).div_euclid(step) * step;
        let rows = &[
            [b, from, 0, 0],
            [from, whole.into(), asks.least.saturating_sub(from).max(-600), 0],
            if is_dwell { [c, from, 0, 0] } else { [feed, guess2.wrapping_sub(guess), 0, 0] },
            if is_dwell { [guess, guess2, 0, 0] } else { [place, from, 0, 0] },
        ];
        if whole { return from + 60 * number(m, kind, value.wrapping_sub(from) / 60, rows, asked as u32); }
        let fits = self.unit == 1
            || ask(m, kind, 61, value % self.unit == 0, &[[feed, 0, 0, 0], [feed, before.0 % self.unit, 0, 0]], 2);
        let unit = if fits { self.unit } else { 1 };
        let from = from.div_euclid(unit) * unit;
        from + unit * number(m, kind, value.wrapping_sub(from) / unit, rows, 10 + asked as u32)
    }
}

/// The coded sequences that go the same way the furthest, one after the other.
fn covers(net: &Net, legs: &[u32], known: &Known) -> Vec<Cover> {
    let mut covers = Vec::new();
    let mut from = 0;
    while from < legs.len() {
        let mut best = Cover { from, until: from, sequence: 0, stop: 0 };
        let mut place = known.last_run[legs[from] as usize] as usize;
        for _ in 0..200 {
            if place == 0 { break; }
            let sequence = known.sequence_at[place - 1];
            let stop = place - 1 - net.starts[sequence as usize];
            place = known.run_before[place - 1] as usize;
            let its = &net.legs_of(sequence)[stop..];
            let shared = its.iter().zip(&legs[from..]).take_while(|(a, b)| a == b).count();
            if from + shared > best.until { best = Cover { from, until: from + shared, sequence, stop }; }
        }
        if best.until > from { covers.push(best); }
        from = best.until.max(from + 1);
    }
    covers
}
