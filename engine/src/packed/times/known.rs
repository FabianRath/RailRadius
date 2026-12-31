//! What the trips coded so far say: their times, which train leaves where at what time, and what was seen last on
//! each leg.

use super::*;

/// So many of a sequence's last different profiles are remembered.
pub(super) const RECENT: usize = 32;

pub(super) const LENGTHS: usize = 160;

/// 24 bits for the usual pairs, 0 for others: whole minutes, or up to 68 and 17 minutes to the second.
pub(super) fn packed((run, dwell): Pair) -> u32 {
    if run % 60 == 0 && dwell % 60 == 0 && (0..60 << 12).contains(&run) && (0..60 << 10).contains(&dwell) {
        1 << 23 | (run as u32 / 60) << 10 | dwell as u32 / 60
    } else if (0..1 << 12).contains(&run) && (0..1 << 10).contains(&dwell) {
        1 << 22 | (run as u32) << 10 | dwell as u32
    } else {
        0
    }
}

pub(super) fn unpacked(kept: u32) -> Pair {
    if kept == 0 { return NO_PAIR; }
    if kept >> 23 == 1 {
        ((kept >> 10 & 0xfff) as i32 * 60, (kept & 0x3ff) as i32 * 60)
    } else {
        ((kept >> 10 & 0xfff) as i32, (kept & 0x3ff) as i32)
    }
}

/// A table of zeros: one kind of table for all, as each kind has code of its own.
#[inline(never)]
pub(super) fn zeros(count: usize) -> Vec<u32> {
    vec![0; count]
}

#[derive(Clone, Copy)]
pub(super) struct Trip {
    pub(super) base: i32,
    pub(super) profile: u32,
    pub(super) sequence: u32,
}

/// The last different times at a place, each with when it was: the pair, the minute of the hour, the time of the day,
/// and what the train took before, hashed.
#[derive(Clone, Copy)]
#[repr(align(64))]
pub(super) struct Lasts(pub(super) [u64; 8]);

// A departure names its trip in 20 bits
const MOST_TRIPS: usize = (1 << 20) - 1;

/// Whether an open table of so many places has room to spare with so many taken: one that fills up is searched ever
/// longer. The sizes the packer asks for leave a fifth free.
fn is_roomy(taken: usize, places: usize) -> bool {
    taken < places - places / 8
}

/// What was coded so far: the trips in the coding order, with their times.
pub(super) struct Known<'a> {
    pub(super) net: &'a Net<'a>,
    pub(super) trips: Vec<Trip>,
    /// Per profile and stop the arrival and the departure, seconds after the trip's first time.
    pub(super) offsets: Vec<i32>,
    pub(super) starts: Vec<usize>,
    /// The profiles by their times: an open hash table of their numbers from 1.
    pub(super) by_times: Vec<u32>,
    /// The trips that run a leg from a time on: an open hash table of trip numbers from 1, under 12 bits of the hash.
    pub(super) departures: Vec<u32>,
    /// How many are noted there.
    pub(super) noted: usize,
    /// Each sequence's trips, from and to.
    pub(super) coded: Vec<(u32, u32)>,
    pub(super) lasts: Vec<Lasts>,
    /// The last times on each leg, packed, and the last dwell before each and a second.
    pub(super) of_leg: Vec<u32>,
    pub(super) before_leg: Vec<u32>,
    /// When trains leave on the legs that some sequence begins with.
    pub(super) leaving: Vec<Vec<u64>>,
    /// And the gone trips of an update that begin there.
    pub(super) gone_leaving: Vec<Vec<u64>>,
    pub(super) begins: Vec<u32>,
    /// Each station's position, km east and north, how many sequences stop there, in powers of 2.
    pub(super) positions: Vec<(f32, f32)>,
    pub(super) size: Vec<u32>,
    /// How often a leg was as expected with such sources agreeing, and how often there was one.
    pub(super) patterns: Vec<(u32, u32)>,
    /// What legs of such a length took on average, per feed: sixteenths of a second times 32, and how many there were.
    pub(super) typical: Vec<u32>,
}

impl<'a> Known<'a> {
    pub(super) fn new(net: &'a Net<'a>, c: &Timetable, departure_bits: u32, profile_bits: u32) -> Self {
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
            lasts: vec![Lasts([0; 8]); net.place_count], of_leg: zeros(legs), before_leg: zeros(legs),
            leaving: vec![Vec::new(); legs], gone_leaving: vec![Vec::new(); legs], begins, positions, size,
            patterns: vec![(4, 5); 1 << PATTERN_BITS], typical: zeros(256 * LENGTHS),
        }
    }

    pub(super) fn profile(&self, profile: u32) -> &[i32] {
        &self.offsets[self.starts[profile as usize]..self.starts[profile as usize + 1]]
    }

    /// The number of a profile, new or known.
    pub(super) fn number(&mut self, offsets: &[i32]) -> u32 {
        let hashed = offsets.iter().fold(0, |hashed, &time| hash(hashed, time as u32));
        let mut slot = hashed as usize % self.by_times.len();
        while self.by_times[slot] != 0 {
            let number = self.by_times[slot] - 1;
            if self.profile(number) == offsets { return number; }
            slot = (slot + 1) % self.by_times.len();
        }
        assert!(is_roomy(self.starts.len(), self.by_times.len()), "The packed file is damaged");
        self.offsets.extend_from_slice(offsets);
        self.starts.push(self.offsets.len());
        self.by_times[slot] = self.starts.len() as u32 - 1;
        self.starts.len() as u32 - 2
    }

    /// The trip that runs a leg from this time on and its stop there, or where to note one.
    pub(super) fn departure(&self, leg: u32, time: i32) -> Result<Train, u32> {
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
    pub(super) fn add(&mut self, base: i32, offsets: &[i32], sequence: u32, slots: &[u32]) -> u32 {
        let profile = self.number(offsets);
        let number = self.trips.len() as u32;
        assert!(self.trips.len() < MOST_TRIPS, "The packed file is damaged");
        self.trips.push(Trip { base, profile, sequence });
        for (i, &leg) in self.net.legs_of(sequence).iter().enumerate() {
            let time = base + offsets[2 * i + 1];
            if self.begins[leg as usize] == 1 { self.leaving[leg as usize].push(time as u64); }
            let mut slot = slots[i] as usize;
            if slot == KNOWN { continue; }
            self.noted += 1;
            assert!(is_roomy(self.noted, self.departures.len()), "The packed file is damaged");
            // Another leg of this trip may have come to stand there
            while self.departures[slot] != 0 { slot = (slot + 1) % self.departures.len(); }
            self.departures[slot] = hash(leg, time as u32) >> 20 << 20 | (number + 1);
        }
        profile
    }

    /// What was seen last at a place: at the same minute of the hour, after the same times (about six legs, three),
    /// about the same time of the day, and at last.
    pub(super) fn recall(&self, place: u32, time: i32, orders: [u32; 2]) -> [Pair; KEYS] {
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

    pub(super) fn remember(&mut self, place: u32, time: i32, orders: [u32; 2], took: Pair) {
        let pair = packed(took);
        if pair == 0 { return; }
        let new = u64::from(pair) << 40 | moment(time, orders);
        let kept = &mut self.lasts[place as usize].0;
        let same = kept.iter().position(|&kept| (kept ^ new) >> 31 == 0 || kept == 0).unwrap_or(kept.len() - 1);
        kept.copy_within(0..same, 1);
        kept[0] = new;
    }

    /// Notes that a sequence's trips are coded, those from the first one on.
    pub(super) fn told(&mut self, sequence: u32, first: u32) {
        self.coded[sequence as usize] = (first, self.trips.len() as u32);
    }

    /// All profiles as the columns have them.
    pub(super) fn profiles(&self) -> Vec<Vec<i32>> {
        (0..self.starts.len() - 1).map(|profile| {
            let mut before = 0;
            let mut times: Vec<i32> = self.profile(profile as u32).iter()
                .map(|&at| { let time = at - before; before = at; time }).collect();
            times[0] = NO_TIME;
            *times.last_mut().unwrap() = NO_TIME;
            times
        }).collect()
    }

    pub(super) fn count(&mut self, pattern: usize, hit: bool) {
        let (hits, all) = &mut self.patterns[pattern];
        *hits += u32::from(hit);
        *all += 1;
        if *all > 1000 { (*hits, *all) = (*hits / 2, *all / 2); }
    }

    /// Which length a leg has, in eighths of a power of 2.
    pub(super) fn length(&self, leg: (u32, u32)) -> usize {
        let (a, b) = (self.positions[leg.0 as usize], self.positions[leg.1 as usize]);
        let (east, north) = (a.0 - b.0, a.1 - b.1);
        let length = (((east * east + north * north).sqrt() * 32.0) as u32).clamp(8, 1 << 19);
        let whole = length.ilog2();
        ((whole - 3) * 8 + (length >> (whole - 3) & 7)) as usize
    }

    /// The seconds such a leg takes a train of this feed.
    pub(super) fn typical(&self, feed: u32, length: usize) -> f32 {
        let kept = self.typical[(feed as usize & 0xff) * LENGTHS + length];
        if kept > 0 { return (kept >> 5) as f32 / 16.0; }
        // 60 km/h and a minute for stopping
        60.0 + ((8 + (length & 7)) << (length >> 3)) as f32 / 32.0 * 60.0
    }

    pub(super) fn took(&mut self, feed: u32, length: usize, run: i32) {
        let kept = &mut self.typical[(feed as usize & 0xff) * LENGTHS + length];
        let count = (*kept & 31).min(29) + 1;
        let mean = (*kept >> 5) as i32;
        *kept = ((mean + (run.clamp(0, 1 << 20) * 16 - mean) / count as i32) as u32) << 5 | count;
    }
}

/// When a trip ran a leg, as [`Lasts`] keeps it: 9 bits of the hour in steps of 10 s, 10 of the day in steps of
/// 256 s, 10 and 11 of what it took before.
pub(super) fn moment(time: i32, orders: [u32; 2]) -> u64 {
    ((time.rem_euclid(HOUR) / 10) as u64) << 31 | ((time / 256).clamp(0, 1023) as u64) << 21
        | u64::from(orders[1] >> 22) << 11 | u64::from(orders[0] >> 21)
}

/// The hashes of the last legs' times after another one.
pub(super) fn orders_after(orders: [u32; 2], took: Pair) -> [u32; 2] {
    let folded = (took.0 as u32).wrapping_mul(0x85EB_CA6B) ^ (took.1 as u32).wrapping_mul(0x27D4_EB2F);
    [orders[0].wrapping_mul(0x9E37_79B1 << 5) ^ folded, orders[1].wrapping_mul(0x9E37_79B1 << 10) ^ folded]
}

/// Where a departure is noted that is noted already.
pub(super) const KNOWN: usize = u32::MAX as usize;

/// The train that runs as this one does right now: its trip and its stop where this one is.
#[derive(Clone, Copy)]
pub(super) struct Train {
    pub(super) trip: u32,
    pub(super) stop: usize,
}

pub(super) const PATTERN_BITS: u32 = 14;
