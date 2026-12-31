//! The trips' columns, told sequence by sequence, so that trains of one line follow each other in every block: each
//! trip's first time as the difference to the last one's, its time profile and its days by their place among those the
//! sequence used last. A profile not among them follows, each time as the difference to the sequence's last profile or
//! else to the last one that rode the leg. Unpacking numbers profiles and day patterns as first used by the trips in
//! their own order again, as Java does.

use std::collections::HashMap;

use super::{Numbers, raw, zigzag};
use crate::blocks::{BlockReader, BlockWriter, NewOrKnown, VarInts};
use crate::data_file::{self, RECENT_PROFILES, time_difference};
use crate::search::lists::MAX_STOPS;
use crate::time::SECONDS_PER_MINUTE;

// The blocks of the quick file, in order
const FIRST_BASE: usize = 0;
const BASE: usize = 1;
const PROFILE: usize = 2;
const DAYS: usize = 3;
const OTHER_DAYS: usize = 4;
const FIRST_TIMES: usize = 5;
const RUN: usize = 6;
const DWELL: usize = 7;
const NEW_RUN: usize = 8;
const NEW_DWELL: usize = 9;
const BLOCKS: usize = 10;

// How many of the profiles and day patterns a sequence used last a trip can name by their place
const SEQUENCE_LIST: usize = 128;
// A time of a profile where the trip has none (Java's `NO_TIME`)
const NONE: i32 = i32::MIN;

/// The stop sequences, and which one each trip runs on.
pub(super) struct Sequences {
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
    pub(super) fn read(stop_counts: &[u8], station_codes: &[u8], id_shared: &[u8], trip_sequence: &[u8])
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
        let mut grouped: Vec<u32> = (0..of_trip.len() as u32).collect();
        grouped.sort_by_key(|&trip| of_trip[trip as usize]);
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
        let mut number = HashMap::new();
        let mut patterns = Vec::new();
        for (trip, _, first) in self.grouped() {
            state.begin(first);
            codes[if first { FIRST_BASE } else { BASE }].put(time_code(bases[trip].wrapping_sub(state.base)));
            state.base = bases[trip];
            let (profile, times) = (profiles.of_trip[trip], &profiles.times[profiles.of_trip[trip] as usize]);
            if let Some(place) = state.profiles.iter().position(|&other| other == profile) {
                codes[PROFILE].put(place as u64 + 1);
            } else {
                codes[PROFILE].put(0);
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
        let (mut state, mut profiles, mut pattern_count) = (State::default(), Profiles::default(), 0u32);
        for (trip, _, first) in self.grouped() {
            state.begin(first);
            let code = codes[if first { FIRST_BASE } else { BASE }].next()?;
            state.base = state.base.wrapping_add(time_difference(code as u32));
            bases[trip] = state.base;
            trip_profile[trip] = match codes[PROFILE].next()? {
                0 => {
                    let stations = self.stations_of(trip);
                    let last = state.profiles.first().map(|&last| &profiles.times[last as usize][..]);
                    let mut times = Vec::with_capacity(2 * stations.len());
                    for (usual, block) in state.legs.usual(stations, last) {
                        times.push(time_of(codes[block].next()?, usual));
                    }
                    state.legs.learn(stations, &times);
                    profiles.number(times)
                }
                place => *state.profiles.get(place as usize - 1).ok_or("A trip names an unknown time profile")?,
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
        let order = self.write_profiles(&profiles.times, &trip_profile, blocks);
        blocks[raw::PROFILE_CODES] = order;
        blocks[raw::TRIP_BASE] = base_differences(&bases);
        write_days(&trip_days, pattern_count, blocks)
    }

    /// Writes the profiles, numbered as the trips first use them, and answers each trip's code (Java's
    /// `profileCodes`).
    fn write_profiles(&self, times: &[Vec<i32>], trip_profile: &[u32], blocks: &mut [Vec<u8>]) -> Vec<u8> {
        let mut differences = Numbers::default();
        let mut codes = Numbers::default();
        let mut number = vec![u32::MAX; times.len()];
        let mut recent = vec![Vec::new(); self.starts.len() - 1];
        let mut next = 0;
        for (&sequence, &profile) in self.of_trip.iter().zip(trip_profile) {
            let new = number[profile as usize] == u32::MAX;
            if new {
                number[profile as usize] = next;
                for &time in &times[profile as usize] {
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
fn write_days(trip_days: &[u32], pattern_count: u32, blocks: &mut [Vec<u8>]) -> Result<Vec<u32>, String> {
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

/// The run and the dwell of the last new profile that rode from a station to the next.
#[derive(Default)]
struct Legs(HashMap<(u32, u32), (i32, i32)>);

impl Legs {
    /// What each time of a new profile is likely to be, and the block its difference to that goes to: as in the
    /// sequence's last profile, or else as the last one that rode the leg.
    fn usual(&self, stations: &[u32], last: Option<&[i32]>) -> impl Iterator<Item = (i32, usize)> {
        let last = last.filter(|last| last.len() == 2 * stations.len());
        (0..2 * stations.len()).map(move |time| {
            let (stop, departure) = (time / 2, time % 2 == 1);
            if stop == 0 {
                return (if departure { 0 } else { NONE }, FIRST_TIMES);
            }
            if departure && stop + 1 == stations.len() {
                return (NONE, FIRST_TIMES);
            }
            let known = last.map(|last| last[time]).or_else(|| {
                let leg = self.0.get(&(stations[stop - 1], stations[stop]))?;
                Some(if departure { leg.1 } else { leg.0 })
            });
            match known {
                Some(usual) => (usual, if departure { DWELL } else { RUN }),
                None => (NONE, if departure { NEW_DWELL } else { NEW_RUN }),
            }
        })
    }

    fn learn(&mut self, stations: &[u32], times: &[i32]) {
        for stop in 1..stations.len() {
            let leg = self.0.entry((stations[stop - 1], stations[stop])).or_default();
            leg.0 = times[2 * stop];
            if stop + 1 < stations.len() {
                leg.1 = times[2 * stop + 1];
            }
        }
    }
}

/// A time as told against the usual one: 0 if it is that, 1 if there is none, else its difference plus 2.
fn residual(time: i32, usual: i32) -> u64 {
    if time == usual {
        0
    } else if time == NONE {
        1
    } else {
        time_code(time.wrapping_sub(if usual == NONE { 0 } else { usual })) + 2
    }
}

fn time_of(residual: u64, usual: i32) -> i32 {
    match residual {
        0 => usual,
        1 => NONE,
        code => time_difference((code - 2) as u32).wrapping_add(if usual == NONE { 0 } else { usual }),
    }
}

/// Java's `BrowserTripTimes.code`: whole minutes as an even number, seconds as an odd one.
fn time_code(seconds: i32) -> u64 {
    if seconds % SECONDS_PER_MINUTE == 0 {
        zigzag(seconds / SECONDS_PER_MINUTE) << 1
    } else {
        zigzag(seconds) << 1 | 1
    }
}

/// The distinct time profiles, and each trip's.
#[derive(Default)]
struct Profiles {
    times: Vec<Vec<i32>>,
    of_trip: Vec<u32>,
    known: HashMap<Vec<i32>, u32>,
}

impl Profiles {
    fn number(&mut self, times: Vec<i32>) -> u32 {
        *self.known.entry(times).or_insert_with_key(|times| {
            self.times.push(times.clone());
            self.times.len() as u32 - 1
        })
    }
}

fn read_profiles(sequence_start: &[u32], blocks: &[&[u8]]) -> Result<Profiles, String> {
    let differences = blocks[raw::DIFFERENCES];
    let read = data_file::profiles(sequence_start, blocks[raw::TRIP_SEQUENCE], blocks[raw::PROFILE_CODES],
                                   differences)?;
    // A profile's numbers end where the next one's begin
    let starts: Vec<usize> = read.starts.iter().map(|&start| (start >> 1) as usize).chain([differences.len()]).collect();
    let times = starts.windows(2).map(|bounds| {
        let mut codes = VarInts::new(&differences[bounds[0]..bounds[1]]);
        std::iter::from_fn(|| codes.has_next().then(|| codes.next()))
            .map(|code| code.map(|code| if code == 0 { NONE } else { time_difference((code - 1) as u32) }))
            .collect::<Result<Vec<_>, _>>()
    }).collect::<Result<_, _>>()?;
    Ok(Profiles { times, of_trip: read.trip_profile, known: HashMap::new() })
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

fn base_differences(bases: &[i32]) -> Vec<u8> {
    let mut codes = Numbers::default();
    let mut before = 0;
    for &base in bases {
        codes.put(time_code(base.wrapping_sub(before)));
        before = base;
    }
    codes.0
}
