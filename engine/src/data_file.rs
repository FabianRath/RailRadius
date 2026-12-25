//! Reading the browser's timetable file of one region (Java's `BrowserDataFile.read`, `BrowserTripTimes.read`,
//! `DayPatterns.readFrom`). Its trips, events and stations are numbered from 0 within the region.

use std::collections::HashSet;
use std::ops::Range;

use crate::blocks::{BlockReader, Ints, Longs, PackedStrings, VarInts, unzigzag};
use crate::days::ServiceDays;
use crate::fast::build::{Source, SourceTrip, StopBits, Times, window};
use crate::time::NO_LEG;

/// The layout version the server writes (`BrowserDataFile.FORMAT_VERSION`).
const FORMAT_VERSION: i32 = 7;
// No real time difference is this low
const NO_TIME: i32 = i32::MIN;
const NO_TIME_CODE: u64 = 0;

pub struct Station<'a> {
    pub id: &'a str,
    pub name: Option<&'a str>,
    pub country: Option<&'a str>,
    pub latitude: Option<f64>,
    pub longitude: Option<f64>,
}

/// What a browser reads: the stations by store index and the trips, their times still packed.
pub struct BrowserData<'a> {
    pub stations: Stations<'a>,
    pub trips: PackedTrips<'a>,
}

/// The file's stations, read as they are asked for.
pub struct Stations<'a> {
    ids: PackedStrings<'a>,
    names: PackedStrings<'a>,
    countries: PackedStrings<'a>,
    latitude_bits: Ints<'a>,
    longitude_bits: Ints<'a>,
}

/// The file's trips: each one's stop sequence, and its times as a profile of differences and a base (#49).
pub struct PackedTrips<'a> {
    station_count: usize,
    event_count: usize,
    sequence_start: Vec<u32>,
    sequence_stations: Ints<'a>,
    trip_sequence: Ints<'a>,
    // Per profile the first byte of its differences << 1 | whether it has every time but the first arrival and the last
    // departure
    profile_start: Vec<u32>,
    differences: &'a [u8],
    // Per trip its profile and base
    trip_codes: &'a [u8],
    no_boarding: Longs<'a>,
    no_alighting: Longs<'a>,
    regular_departure: Longs<'a>,
    day_patterns: PackedDays<'a>,
    trip_day_pattern: Ints<'a>,
    trip_quality: &'a [u8],
}

/// The distinct running days: each pattern's first word, its words as CSR, and the patterns that are every day.
struct PackedDays<'a> {
    first_words: Ints<'a>,
    word_start: Ints<'a>,
    words: Longs<'a>,
    every_day_patterns: Ints<'a>,
}

pub fn read(bytes: &[u8]) -> Result<BrowserData<'_>, String> {
    let mut reader = BlockReader::new(bytes, FORMAT_VERSION)?;
    reader.bytes()?; // the notice
    let stations = Stations::read(&mut reader)?;
    let sequence_stop_counts = reader.raw_ints()?;
    let sequence_stations = reader.raw_ints()?;
    let trip_sequence = reader.raw_ints()?;
    let mut sequence_start = Vec::with_capacity(sequence_stop_counts.len() + 1);
    sequence_start.push(0);
    let mut stops = 0;
    for count in sequence_stop_counts.iter() {
        stops += count as u32;
        sequence_start.push(stops);
    }
    let profiles = reader.bytes()?;
    let differences = reader.bytes()?;
    let profile_start = profile_starts(profiles, differences)?;
    let trip_codes = reader.bytes()?;
    let event_count = count_events(&sequence_stop_counts, &trip_sequence, trip_codes, profile_start.len())?;
    let no_boarding = reader.raw_longs()?;
    let no_alighting = reader.raw_longs()?;
    let day_patterns = PackedDays {
        first_words: reader.raw_ints()?,
        word_start: reader.raw_ints()?,
        words: reader.raw_longs()?,
        every_day_patterns: reader.raw_ints()?,
    };
    let trip_day_pattern = reader.raw_ints()?;
    let trip_quality = reader.bytes()?;
    let regular_departure = reader.raw_longs()?;
    reader.check_all_read()?;
    let trips = PackedTrips {
        station_count: stations.len(),
        event_count,
        sequence_start,
        sequence_stations,
        trip_sequence,
        profile_start,
        differences,
        trip_codes,
        no_boarding,
        no_alighting,
        regular_departure,
        day_patterns,
        trip_day_pattern,
        trip_quality,
    };
    Ok(BrowserData { stations, trips })
}

impl Source for PackedTrips<'_> {
    fn station_count(&self) -> usize {
        self.station_count
    }

    fn trips(&self) -> impl Iterator<Item = SourceTrip> {
        let mut codes = VarInts::new(self.trip_codes);
        let mut next_event = 0;
        self.trip_sequence.iter().enumerate().map(move |(index, sequence)| {
            let profile = codes.next().expect("read before") as u32;
            let base = value(codes.next().expect("read before"));
            let stops = self.sequence(sequence as usize);
            let first_event = next_event;
            next_event += stops.len();
            SourceTrip {
                index,
                first_event,
                stop_count: stops.len(),
                sequence: sequence as usize,
                first_sequence_stop: stops.start,
                day_pattern: self.trip_day_pattern.get(index) as usize,
                quality: self.trip_quality[index],
                profile,
                base,
                whole: self.profile_start[profile as usize] & 1 != 0,
            }
        })
    }

    fn sequence_count(&self) -> usize {
        self.sequence_start.len() - 1
    }

    #[inline(always)]
    fn sequence(&self, sequence: usize) -> Range<usize> {
        self.sequence_start[sequence] as usize..self.sequence_start[sequence + 1] as usize
    }

    #[inline(always)]
    fn station_at(&self, sequence_stop: usize) -> u32 {
        self.sequence_stations.get(sequence_stop) as u32
    }

    #[inline(always)]
    fn times(&self, trip: &SourceTrip, times: &mut Times) {
        let mut differences = &self.differences[(self.profile_start[trip.profile as usize] >> 1) as usize..];
        // A trip without a time has no differences either, so its base is never used
        let mut previous_seconds = trip.base;
        let (mut leaves, mut ascending) = (0, true);
        let mut next = || {
            let (&first, rest) = differences.split_first().expect("read before");
            differences = rest;
            let mut code = u32::from(first);
            // Most take one byte or two
            if first & 0x80 != 0 {
                code &= 0x7f;
                let mut shift = 7;
                loop {
                    let (&byte, rest) = differences.split_first().expect("read before");
                    differences = rest;
                    code |= u32::from(byte & 0x7f) << shift;
                    shift += 7;
                    if byte & 0x80 == 0 {
                        break;
                    }
                }
            }
            if code == NO_TIME_CODE as u32 {
                return NO_LEG;
            }
            let difference = unzigzag(u64::from(code - 1));
            ascending &= difference >= 0;
            previous_seconds = previous_seconds.wrapping_add(difference);
            previous_seconds
        };
        let arrivals = times.arrivals.iter_mut().zip(&mut times.departures);
        for (stop, (arrival, departure)) in arrivals.enumerate().take(trip.stop_count) {
            *arrival = next();
            *departure = next();
            leaves |= u128::from(*departure != NO_LEG) << stop;
        }
        (times.leaves, times.steady) = (leaves, ascending && trip.whole);
    }

    #[inline(always)]
    fn stops(&self, trip: &SourceTrip) -> StopBits {
        let bits = |words: &Longs| window(trip.first_event, |index| words.word(index));
        StopBits {
            no_boarding: bits(&self.no_boarding),
            no_alighting: bits(&self.no_alighting),
            regular: bits(&self.regular_departure),
        }
    }

    fn day_patterns(&self) -> impl Iterator<Item = ServiceDays> {
        let days = &self.day_patterns;
        let every_day: HashSet<i32> = days.every_day_patterns.iter().collect();
        days.first_words.iter().enumerate().map(move |(pattern, first_word)| {
            if every_day.contains(&(pattern as i32)) {
                return ServiceDays::every_day();
            }
            let words = days.word_start.get(pattern) as usize..days.word_start.get(pattern + 1) as usize;
            ServiceDays::new(first_word, words.map(|word| days.words.word(word)).collect())
        })
    }
}

impl PackedTrips<'_> {
    pub fn event_count(&self) -> usize {
        self.event_count
    }
}

impl<'a> Stations<'a> {
    fn read(reader: &mut BlockReader<'a>) -> Result<Stations<'a>, String> {
        let stations = Stations {
            ids: PackedStrings::read(reader)?,
            names: PackedStrings::read(reader)?,
            countries: PackedStrings::read(reader)?,
            latitude_bits: reader.raw_ints()?,
            longitude_bits: reader.raw_ints()?,
        };
        Ok(stations)
    }

    pub fn len(&self) -> usize {
        self.ids.len()
    }

    /// How much text the stations have.
    pub fn text_bytes(&self) -> usize {
        self.ids.bytes() + self.names.bytes() + self.countries.bytes()
    }

    pub fn iter(&self) -> impl Iterator<Item = Result<Station<'a>, String>> {
        (0..self.len()).map(|index| {
            Ok(Station {
                id: self.ids.get(index)?,
                name: Some(self.names.get(index)?).filter(|name| !name.is_empty()),
                country: Some(self.countries.get(index)?).filter(|country| !country.is_empty()),
                latitude: coordinate(self.latitude_bits.get(index)),
                longitude: coordinate(self.longitude_bits.get(index)),
            })
        })
    }
}

// Floats, NaN where the station has none
fn coordinate(bits: i32) -> Option<f64> {
    let degrees = f32::from_bits(bits as u32);
    if degrees.is_nan() { None } else { Some(f64::from(degrees)) }
}

/// How many events the trips have; fails if one names an unknown stop sequence or time profile, or has no code.
fn count_events(sequence_stop_counts: &Ints, trip_sequence: &Ints, trip_codes: &[u8], profile_count: usize)
                -> Result<usize, String> {
    let mut codes = VarInts::new(trip_codes);
    let mut events = 0;
    for sequence in trip_sequence.iter() {
        if sequence as usize >= sequence_stop_counts.len() {
            return Err("A trip names an unknown stop sequence".to_string());
        }
        events += sequence_stop_counts.get(sequence as usize) as usize;
        if codes.next()? >= profile_count as u64 {
            return Err("A trip names an unknown time profile".to_string());
        }
        codes.next()?;
    }
    codes.check_all_read()?;
    Ok(events)
}

/// Per profile the byte its differences start at << 1 | whether it has every time a trip can have; fails if the counts
/// don't match the differences.
fn profile_starts(stop_counts: &[u8], differences: &[u8]) -> Result<Vec<u32>, String> {
    let count = stop_counts.iter().filter(|&&byte| byte & 0x80 == 0).count();
    let mut stop_counts = VarInts::new(stop_counts);
    let mut starts = Vec::with_capacity(count);
    let mut at = 0;
    while stop_counts.has_next() {
        starts.push(profile_start(&mut at, 2 * stop_counts.next()? as usize, differences)?);
    }
    if at != differences.len() {
        return Err(format!("{} bytes of numbers left", differences.len() - at));
    }
    Ok(starts)
}

/// One profile's, moving on to the next. A function of its own, so that the browser soon compiles it well.
#[inline(never)]
fn profile_start(at: &mut usize, count: usize, differences: &[u8]) -> Result<u32, String> {
    let start = *at;
    let mut whole = true;
    for i in 0..count {
        let has_time = differences.get(*at).is_some_and(|&byte| byte != NO_TIME_CODE as u8);
        whole &= i == 0 || has_time != (i == count - 1);
        while *differences.get(*at).ok_or("Numbers end inside one")? & 0x80 != 0 {
            *at += 1;
        }
        *at += 1;
    }
    Ok((start as u32) << 1 | u32::from(whole))
}

fn value(code: u64) -> i32 {
    if code == NO_TIME_CODE { NO_TIME } else { unzigzag(code - 1) }
}
