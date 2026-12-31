//! The trips' columns, told sequence by sequence, so that trains of one line follow each other in every block: each
//! trip's first time as the difference to the last one's, its time profile and its days by their place among those the
//! sequence used last. A profile not among them follows, each time as the difference to the sequence's last profile or
//! else to the last one that rode the leg. Unpacking numbers profiles and day patterns as first used by the trips in
//! their own order again, as Java does.


use super::hash::FastMap;
use super::profiles::{Legs, NONE, Times, read_profiles, residual, time_code, time_of};
use super::{Numbers, raw};
use crate::blocks::{BlockReader, BlockWriter, NewOrKnown, VarInts};
use crate::data_file::{self, RECENT_PROFILES, time_difference};
use crate::search::lists::MAX_STOPS;

// The blocks of the quick file, in order
const FIRST_BASE: usize = 0;
const BASE: usize = 1;
const PROFILE: usize = 2;
const DAYS: usize = 3;
const OTHER_DAYS: usize = 4;
pub(super) const FIRST_TIMES: usize = 5;
pub(super) const RUN: usize = 6;
pub(super) const DWELL: usize = 7;
pub(super) const NEW_RUN: usize = 8;
pub(super) const NEW_DWELL: usize = 9;
const OTHER_PROFILE: usize = 10;
const BLOCKS: usize = 11;

// How many of the profiles and day patterns a sequence used last a trip can name by their place
const SEQUENCE_LIST: usize = 128;

/// The stop sequences, and which one each trip runs on.
pub(crate) struct Sequences {
    // Where each sequence's stations begin, and one more
    starts: Vec<u32>,
    stations: Vec<u32>,
    of_trip: Vec<u32>,
    // Where each trip's events begin, and one more
    first_event: Vec<usize>,
    // The trips by sequence, those of one in their own order
    grouped: Vec<u32>,
}

impl Sequences {
    pub(crate) fn read(stop_counts: &[u8], station_codes: &[u8], id_shared: &[u8], trip_sequence: &[u8])
                       -> Result<Sequences, String> {
        let mut starts = vec![0u32];
        let mut counts = VarInts::new(stop_counts);
        while counts.has_next() {
            let stops = counts.next()?;
            if stops > MAX_STOPS as u64 {
                return Err("A stop sequence has too many stops".to_string());
            }
            starts.push(starts[starts.len() - 1].checked_add(stops as u32).ok_or("Too many stops")?);
        }
        let stops = starts[starts.len() - 1] as usize;
        // Each takes a byte at least
        if stops > station_codes.len() {
            return Err("Not a station for each stop".to_string());
        }
        let stations = data_file::sequence_stations(station_codes, stops, VarInts::new(id_shared).count())?;
        let mut codes = NewOrKnown::new(trip_sequence);
        let (mut of_trip, mut first_event, mut events) = (Vec::new(), vec![0], 0);
        while codes.has_next() {
            let sequence = codes.next()? as usize;
            let next = starts.get(sequence + 1).ok_or("A trip names an unknown stop sequence")?;
            events += (next - starts[sequence]) as usize;
            of_trip.push(sequence as u32);
            first_event.push(events);
        }
        let grouped = by_sequence(&of_trip, starts.len() - 1);
        Ok(Sequences { starts, stations, of_trip, first_event, grouped })
    }

    pub(super) fn event_count(&self) -> usize {
        self.first_event[self.of_trip.len()]
    }

    /// Each trip with its events, those of one sequence after each other, and whether it is the sequence's first.
    pub(super) fn grouped(&self) -> impl Iterator<Item = (usize, std::ops::Range<usize>, bool)> + '_ {
        self.grouped.iter().enumerate().map(|(place, &trip)| {
            let trip = trip as usize;
            let first = place == 0 || self.of_trip[self.grouped[place - 1] as usize] != self.of_trip[trip];
            (trip, self.first_event[trip]..self.first_event[trip + 1], first)
        })
    }

    fn stations_of(&self, trip: usize) -> &[u32] {
        let sequence = self.of_trip[trip] as usize;
        &self.stations[self.starts[sequence] as usize..self.starts[sequence + 1] as usize]
    }

    /// Writes the trips' blocks; answers the day patterns in the order the blocks number them.
    pub(super) fn pack(&self, blocks: &[&[u8]], out: &mut BlockWriter) -> Result<Vec<u32>, String> {
        let profiles = read_profiles(&self.starts, blocks)?;
        let bases = read_bases(blocks[raw::TRIP_BASE])?;
        let days: Vec<u32> = blocks[raw::TRIP_DAYS].as_chunks().0.iter()
            .map(|&two| u32::from(u16::from_le_bytes(two)))
            .collect();
        let mut codes: [Numbers; BLOCKS] = Default::default();
        let mut state = State::default();
        // Each profile's and pattern's number in the quick file, as it first comes there
        let mut profile_numbers = vec![u32::MAX; profiles.times.len()];
        let mut next_profile = 0;
        let mut number = FastMap::default();
        let mut patterns = Vec::new();
        for (trip, _, first) in self.grouped() {
            state.begin(first);
            codes[if first { FIRST_BASE } else { BASE }].put(time_code(bases[trip].wrapping_sub(state.base)));
            state.base = bases[trip];
            let (profile, times) = (profiles.of_trip[trip], &profiles.times[profiles.of_trip[trip] as usize]);
            let known = profile_numbers[profile as usize];
            if let Some(place) = state.profiles.iter().position(|&other| other == profile) {
                codes[PROFILE].put(place as u64 + 2);
            } else if known != u32::MAX {
                codes[PROFILE].put(1);
                codes[OTHER_PROFILE].put(u64::from(next_profile - known));
            } else {
                codes[PROFILE].put(0);
                profile_numbers[profile as usize] = next_profile;
                next_profile += 1;
                let stations = self.stations_of(trip);
                if times.len() != 2 * stations.len() {
                    return Err("A time profile of another length than its trip".to_string());
                }
                let last = state.profiles.first().map(|&last| &profiles.times[last as usize][..]);
                for (&time, (usual, block)) in times.iter().zip(state.legs.usual(stations, last)) {
                    codes[block].put(residual(time, usual));
                }
                state.legs.learn(stations, times);
            }
            to_front(&mut state.profiles, profile);
            let pattern = *number.entry(days[trip]).or_insert_with(|| {
                patterns.push(days[trip]);
                patterns.len() as u32 - 1
            });
            if let Some(place) = state.days.iter().position(|&other| other == pattern) {
                codes[DAYS].put(place as u64 + 1);
            } else {
                codes[DAYS].put(0);
                // The next new one is 0; else its place among all used so far, the last one first
                let place = state.all_days.iter().rev().position(|&other| other == pattern);
                codes[OTHER_DAYS].put(place.map_or(0, |place| place as u64 + 1));
                move_to_end(&mut state.all_days, place, pattern);
            }
            to_front(&mut state.days, pattern);
        }
        for block in &codes {
            out.bytes(&block.0);
        }
        Ok(patterns)
    }

    /// Fills the trips' blocks of the unpacked file; answers the number the unpacked file gives each day pattern of the
    /// quick file.
    pub(super) fn unpack(&self, reader: &mut BlockReader, blocks: &mut [Vec<u8>]) -> Result<Vec<u32>, String> {
        let mut codes = Vec::with_capacity(BLOCKS);
        for _ in 0..BLOCKS {
            codes.push(VarInts::new(reader.bytes()?));
        }
        let trips = self.of_trip.len();
        let (mut bases, mut trip_profile, mut trip_days) = (vec![0; trips], vec![0; trips], vec![0; trips]);
        let (mut state, mut profiles, mut pattern_count) = (State::default(), Times::new(), 0u32);
        // The profiles in the sequence's list are numbers of `profiles`, not of the trips' own file
        let mut usual = Vec::new();
        for (trip, _, first) in self.grouped() {
            state.begin(first);
            let code = codes[if first { FIRST_BASE } else { BASE }].next()?;
            state.base = state.base.wrapping_add(time_difference(code as u32));
            bases[trip] = state.base;
            trip_profile[trip] = match codes[PROFILE].next()? {
                0 => {
                    let stations = self.stations_of(trip);
                    let last = state.profiles.first().map(|&last| profiles.get(last));
                    usual.clear();
                    usual.extend(state.legs.usual(stations, last));
                    for &(usual, block) in &usual {
                        profiles.values.push(time_of(codes[block].next()?, usual));
                    }
                    let number = profiles.close()?;
                    state.legs.learn(stations, profiles.get(number));
                    number
                }
                1 => {
                    let below = codes[OTHER_PROFILE].next()?;
                    let number = (profiles.count() as u64).checked_sub(below).filter(|_| below > 0);
                    number.ok_or("A trip names an unknown time profile")? as u32
                }
                place => *state.profiles.get(place as usize - 2).ok_or("A trip names an unknown time profile")?,
            };
            to_front(&mut state.profiles, trip_profile[trip]);
            trip_days[trip] = match codes[DAYS].next()? {
                0 => {
                    let place = (codes[OTHER_DAYS].next()? as usize).checked_sub(1);
                    let pattern = match place {
                        Some(place) => {
                            let at = state.all_days.len().checked_sub(place + 1);
                            state.all_days[at.ok_or("A trip names unknown days")?]
                        }
                        None => {
                            pattern_count += 1;
                            pattern_count - 1
                        }
                    };
                    move_to_end(&mut state.all_days, place, pattern);
                    pattern
                }
                place => *state.days.get(place as usize - 1).ok_or("A trip names unknown days")?,
            };
            to_front(&mut state.days, trip_days[trip]);
        }
        for block in codes {
            block.check_all_read()?;
        }
        let order = self.write_profiles(&profiles, &trip_profile, blocks);
        blocks[raw::PROFILE_CODES] = order;
        blocks[raw::TRIP_BASE] = base_differences(&bases);
        write_days(&trip_days, pattern_count, blocks)
    }

    /// Writes the profiles, numbered as the trips first use them, and answers each trip's code (Java's
    /// `profileCodes`).
    pub(crate) fn write_profiles(&self, profiles: &Times, trip_profile: &[u32], blocks: &mut [Vec<u8>]) -> Vec<u8> {
        let mut differences = Numbers::default();
        let mut codes = Numbers::default();
        let mut number = vec![u32::MAX; profiles.count()];
        let mut recent = vec![Vec::new(); self.starts.len() - 1];
        let mut next = 0;
        for (&sequence, &profile) in self.of_trip.iter().zip(trip_profile) {
            let new = number[profile as usize] == u32::MAX;
            if new {
                number[profile as usize] = next;
                for &time in profiles.get(profile) {
                    differences.put(if time == NONE { 0 } else { time_code(time) + 1 });
                }
            }
            let own = number[profile as usize];
            let last: &mut Vec<u32> = &mut recent[sequence as usize];
            let place = last.iter().position(|&other| other == own);
            codes.put(match place {
                _ if new => 0,
                Some(place) => place as u64 + 1,
                None => (RECENT_PROFILES + (next - own) as usize) as u64,
            });
            next += u32::from(new);
            move_up(last, place, own);
            last.truncate(RECENT_PROFILES);
        }
        blocks[raw::DIFFERENCES] = differences.0;
        codes.0
    }
}

/// Writes each trip's day pattern, numbered as the trips first use them; answers each pattern's number.
pub(crate) fn write_days(trip_days: &[u32], pattern_count: u32, blocks: &mut [Vec<u8>]) -> Result<Vec<u32>, String> {
    if pattern_count > u32::from(u16::MAX) + 1 {
        return Err("Too many day patterns".to_string());
    }
    let mut number = vec![u32::MAX; pattern_count as usize];
    let mut next = 0;
    blocks[raw::TRIP_DAYS] = trip_days.iter()
        .flat_map(|&pattern| {
            let own = &mut number[pattern as usize];
            if *own == u32::MAX {
                *own = next;
                next += 1;
            }
            (*own as u16).to_le_bytes()
        })
        .collect();
    Ok(number)
}

/// What a trip is told against: the last ones of its sequence, and of all.
#[derive(Default)]
struct State {
    // Of the sequence's last trip
    base: i32,
    // The sequence's, the last used first
    profiles: Vec<u32>,
    days: Vec<u32>,
    // All day patterns used so far, the last used at the end: they are many, and a new one is put there at once
    all_days: Vec<u32>,
    legs: Legs,
}

impl State {
    fn begin(&mut self, sequence: bool) {
        if sequence {
            self.base = 0;
            self.profiles.clear();
            self.days.clear();
        }
    }
}

/// Moves the value found so many places from the end to the end, or puts it there.
fn move_to_end(list: &mut Vec<u32>, place: Option<usize>, value: u32) {
    match place {
        Some(place) => {
            let at = list.len() - 1 - place;
            list[at..].rotate_left(1);
        }
        None => list.push(value),
    }
}

/// Moves the value found at the place to the front of the list, or puts it there.
fn move_up(list: &mut Vec<u32>, place: Option<usize>, value: u32) {
    match place {
        Some(place) => list[..=place].rotate_right(1),
        None => list.insert(0, value),
    }
}

/// [`move_up`] in a sequence's list, which keeps only so many.
fn to_front(list: &mut Vec<u32>, value: u32) {
    let place = list.iter().position(|&other| other == value);
    move_up(list, place, value);
    list.truncate(SEQUENCE_LIST);
}

/// The trips by sequence, those of one in their own order: counted, then each put at its sequence's next place.
fn by_sequence(of_trip: &[u32], sequences: usize) -> Vec<u32> {
    let mut next = vec![0; sequences];
    of_trip.iter().for_each(|&sequence| next[sequence as usize] += 1);
    let mut start = 0;
    for place in &mut next {
        start += std::mem::replace(place, start);
    }
    let mut grouped = vec![0; of_trip.len()];
    for (trip, &sequence) in of_trip.iter().enumerate() {
        grouped[next[sequence as usize] as usize] = trip as u32;
        next[sequence as usize] += 1;
    }
    grouped
}

/// Each trip's first time, from its difference to the trip's before.
fn read_bases(differences: &[u8]) -> Result<Vec<i32>, String> {
    let mut codes = VarInts::new(differences);
    let mut base = 0i32;
    std::iter::from_fn(|| codes.has_next().then(|| codes.next()))
        .map(|code| {
            base = base.wrapping_add(time_difference(code? as u32));
            Ok(base)
        })
        .collect()
}

pub(crate) fn base_differences(bases: &[i32]) -> Vec<u8> {
    let mut codes = Numbers::default();
    let mut before = 0;
    for &base in bases {
        codes.put(time_code(base.wrapping_sub(before)));
        before = base;
    }
    codes.0
}
