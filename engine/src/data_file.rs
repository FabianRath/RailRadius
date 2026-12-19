//! Reading the browser's timetable file of one region (Java's `BrowserDataFile.read`, `BrowserTripTimes.read`,
//! `DayPatterns.readFrom`). Its trips, events and stations are numbered from 0 within the region.

use crate::blocks::{BlockReader, PackedStrings, VarInts, unzigzag};
use crate::days::{DayPatterns, ServiceDays};
use crate::store::{NO_LEG, Parts, Store};

/// The layout version the server writes (`BrowserDataFile.FORMAT_VERSION`).
const FORMAT_VERSION: i32 = 6;
// No real time difference is this low
const NO_TIME: i32 = i32::MIN;
const NO_TIME_CODE: u64 = 0;

pub struct Station {
    pub id: String,
    pub name: Option<String>,
    pub country: Option<String>,
    pub latitude: Option<f64>,
    pub longitude: Option<f64>,
}

/// What a browser reads: the stations by store index and the store.
pub struct BrowserData {
    pub stations: Vec<Station>,
    pub store: Store,
}

pub fn read(bytes: &[u8]) -> Result<BrowserData, String> {
    let mut reader = BlockReader::new(bytes, FORMAT_VERSION)?;
    reader.bytes()?; // the notice
    let stations = read_stations(&mut reader)?;
    let sequence_stop_counts = reader.ints()?;
    let sequence_stations = reader.ints()?;
    let trip_sequence = reader.ints()?;
    let trip_first_event = trip_first_events(&sequence_stop_counts, &trip_sequence)?;
    let ev_station = event_stations(&sequence_stop_counts, &sequence_stations, &trip_sequence, &trip_first_event);
    let (ev_arr_sec, ev_dep_sec) = read_times(&mut reader, &trip_first_event)?;
    let day_patterns = read_day_patterns(&mut reader)?;
    let trip_day_pattern = reader.ints()?;
    let trip_quality = reader.bytes()?;
    let regular_departure = reader.longs()?;
    reader.check_all_read()?;
    let store = Store::new(Parts {
        station_count: stations.len(),
        trip_first_event,
        ev_station,
        ev_dep_sec,
        ev_arr_sec,
        day_patterns,
        trip_day_pattern,
        trip_quality,
        regular_departure,
    })?;
    Ok(BrowserData { stations, store })
}

fn read_stations(reader: &mut BlockReader) -> Result<Vec<Station>, String> {
    let ids = PackedStrings::read(reader)?;
    let names = PackedStrings::read(reader)?;
    let countries = PackedStrings::read(reader)?;
    let latitude_bits = reader.ints()?;
    let longitude_bits = reader.ints()?;
    (0..ids.len())
        .map(|index| {
            Ok(Station {
                id: ids.get(index)?,
                name: empty_as_none(names.get(index)?),
                country: empty_as_none(countries.get(index)?),
                latitude: coordinate(latitude_bits[index]),
                longitude: coordinate(longitude_bits[index]),
            })
        })
        .collect()
}

fn empty_as_none(value: String) -> Option<String> {
    if value.is_empty() { None } else { Some(value) }
}

// Floats, NaN where the station has none
fn coordinate(bits: i32) -> Option<f64> {
    let degrees = f32::from_bits(bits as u32);
    if degrees.is_nan() { None } else { Some(f64::from(degrees)) }
}

fn trip_first_events(sequence_stop_counts: &[i32], trip_sequence: &[i32]) -> Result<Vec<i32>, String> {
    let mut first_events = vec![0; trip_sequence.len() + 1];
    for (trip, &sequence) in trip_sequence.iter().enumerate() {
        let stops = *sequence_stop_counts.get(sequence as usize).ok_or("A trip names an unknown stop sequence")?;
        first_events[trip + 1] = first_events[trip] + stops;
    }
    Ok(first_events)
}

/// Each trip's sequence's stations, as its events' stations.
fn event_stations(counts: &[i32], stations: &[i32], trip_sequence: &[i32], trip_first_event: &[i32]) -> Vec<i32> {
    let mut sequence_start = vec![0usize; counts.len() + 1];
    for (sequence, &count) in counts.iter().enumerate() {
        sequence_start[sequence + 1] = sequence_start[sequence] + count as usize;
    }
    let mut ev_station = Vec::with_capacity(trip_first_event[trip_sequence.len()] as usize);
    for &sequence in trip_sequence {
        let start = sequence_start[sequence as usize];
        ev_station.extend_from_slice(&stations[start..start + counts[sequence as usize] as usize]);
    }
    ev_station
}

/// Each event's arrival and departure seconds: per trip a profile of differences and a base (#49).
fn read_times(reader: &mut BlockReader, trip_first_event: &[i32]) -> Result<(Vec<i32>, Vec<i32>), String> {
    let stop_counts = reader.bytes()?;
    let profile_bytes = reader.bytes()?;
    let trip_bytes = reader.bytes()?;
    let mut profile_stop_counts = VarInts::new(&stop_counts);
    let mut profile_differences = VarInts::new(&profile_bytes);
    let mut trip_codes = VarInts::new(&trip_bytes);
    let mut profile_start = vec![0usize];
    let mut differences = Vec::new();
    while profile_stop_counts.has_next() {
        let values = 2 * profile_stop_counts.next()?;
        for _ in 0..values {
            differences.push(value(profile_differences.next()?));
        }
        profile_start.push(differences.len());
    }
    profile_differences.check_all_read()?;
    let trip_count = trip_first_event.len() - 1;
    let event_count = trip_first_event[trip_count] as usize;
    let mut ev_arr_sec = vec![0; event_count];
    let mut ev_dep_sec = vec![0; event_count];
    for trip in 0..trip_count {
        let profile = trip_codes.next()? as usize;
        let first_event = trip_first_event[trip] as usize;
        let start = *profile_start.get(profile).ok_or("A trip names an unknown time profile")?;
        // A trip without a time has no differences either, so its base is never read
        let mut previous_seconds = value(trip_codes.next()?);
        for event in first_event..trip_first_event[trip + 1] as usize {
            let at = start + 2 * (event - first_event);
            ev_arr_sec[event] = seconds(differences[at], previous_seconds);
            if ev_arr_sec[event] != NO_LEG {
                previous_seconds = ev_arr_sec[event];
            }
            ev_dep_sec[event] = seconds(differences[at + 1], previous_seconds);
            if ev_dep_sec[event] != NO_LEG {
                previous_seconds = ev_dep_sec[event];
            }
        }
    }
    trip_codes.check_all_read()?;
    Ok((ev_arr_sec, ev_dep_sec))
}

fn value(code: u64) -> i32 {
    if code == NO_TIME_CODE { NO_TIME } else { unzigzag(code - 1) }
}

fn seconds(difference: i32, previous_seconds: i32) -> i32 {
    if difference == NO_TIME { NO_LEG } else { previous_seconds.wrapping_add(difference) }
}

/// Each pattern's first word, its words as CSR, and the patterns that are every day.
fn read_day_patterns(reader: &mut BlockReader) -> Result<DayPatterns, String> {
    let first_words = reader.ints()?;
    let word_start = reader.ints()?;
    let words = reader.longs()?;
    let every_day_patterns = reader.ints()?;
    let mut patterns: Vec<ServiceDays> = (0..first_words.len())
        .map(|pattern| {
            let range = word_start[pattern] as usize..word_start[pattern + 1] as usize;
            ServiceDays::new(first_words[pattern], words[range].to_vec())
        })
        .collect();
    for pattern in every_day_patterns {
        patterns[pattern as usize] = ServiceDays::every_day();
    }
    Ok(DayPatterns::new(patterns))
}
