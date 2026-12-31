//! Reading the browser's timetable file of one region, as Java's `BrowserDataFile` and `BrowserTripTimes` write it
//! (the tests' `BrowserDataReader` reads it in Java). Its trips, events and stations are numbered from 0
//! within the region.
//!
//! Stations and trips stand in an order that follows from the values in the file alone (Java's `ContentOrder`, #486):
//! stations by the UTF-8 bytes of their IDs; trips by their stations' numbers (a trip that ends first first), then
//! arrival and departure of stop after stop (none before every time), the quality byte, stop by stop no boarding, then
//! no alighting, and the days (first the trip that runs on the first day only one of the two has, "every day" before
//! all). No two trips are alike in all of these. No coordinate takes part. Nothing here relies on the order yet; an
//! unpacker that numbers trips itself has to follow it.

use std::ops::Range;

use crate::blocks::{BlockReader, FrontCoded, Longs, NewOrKnown, PackedStrings, VarInts, unzigzag};
use crate::days::ServiceDays;
use crate::search::build::{Source, SourceTrip, StopBits, Times, window, window_of};
use crate::time::{NO_LEG, SECONDS_PER_MINUTE};

/// The layout version the server writes (`BrowserDataFile.FORMAT_VERSION`).
pub(crate) const FORMAT_VERSION: i32 = 13;
// How many of the last used profiles of each stop sequence a trip can name by their place
pub(crate) const RECENT_PROFILES: usize = 8;
const NO_TIME_CODE: u32 = 0;
const COORDINATE_BYTES: usize = 4;

pub struct Station<'a> {
    pub id: String,
    pub name: Option<&'a str>,
    pub country: Option<&'a str>,
    pub latitude: Option<f64>,
    pub longitude: Option<f64>,
}

/// The file's stations, read as they are asked for.
pub struct Stations<'a> {
    ids: FrontCoded<'a>,
    names: PackedStrings<'a>,
    countries: PackedStrings<'a>,
    count: usize,
    // A float each, the lowest bytes of all stations first
    latitudes: &'a [u8],
    longitudes: &'a [u8],
    // The cities that are a start (#423): their IDs, how many stations each has, and those
    city_ids: PackedStrings<'a>,
    city_sizes: &'a [u8],
    city_stations: &'a [u8],
}

/// The file's trips: each one's stop sequence, and its times as a profile of differences and a base (#49).
pub struct PackedTrips<'a> {
    station_count: usize,
    event_count: usize,
    sequence_start: Vec<u32>,
    sequence_stations: Vec<u32>,
    trip_sequence: &'a [u8],
    // Per profile the first byte of its differences << 1 | whether it has every time but the first arrival and the last
    // departure
    profile_start: Vec<u32>,
    differences: &'a [u8],
    trip_profile: Vec<u32>,
    // Per trip the time its differences start from, as the difference to the trip's before
    trip_base: &'a [u8],
    no_boarding: Longs<'a>,
    no_alighting: Longs<'a>,
    // A bit per event, unset for the rare departures
    regular_departure: Vec<u64>,
    // Per station the least minutes of a change, and of one onto the departures with check-in, a bit per event
    change_minutes: &'a [u8],
    check_in_minutes: &'a [u8],
    check_in: Vec<u64>,
    cities: Vec<Vec<u32>>,
    day_patterns: PackedDays<'a>,
    // Two bytes each
    trip_day_pattern: &'a [u8],
    trip_quality: &'a [u8],
    feed_ends: Vec<(u32, i32)>,
}

/// The distinct running days: each pattern's first word and how many it has, all words, and the patterns that are every
/// day.
struct PackedDays<'a> {
    first_words: &'a [u8],
    word_counts: &'a [u8],
    words: Longs<'a>,
    every_day_patterns: &'a [u8],
}

/// The file's first blocks: its stations.
pub fn stations(bytes: &[u8]) -> Result<Stations<'_>, String> {
    Ok(up_to_the_stations(bytes)?.1)
}

fn up_to_the_stations(bytes: &[u8]) -> Result<(BlockReader<'_>, Stations<'_>), String> {
    let mut reader = BlockReader::new(bytes, FORMAT_VERSION)?;
    reader.bytes()?; // the notice
    let stations = Stations::read(&mut reader)?;
    Ok((reader, stations))
}

/// The whole file, checked: its trips, their times still packed.
pub fn read(bytes: &[u8]) -> Result<PackedTrips<'_>, String> {
    let (mut reader, stations) = up_to_the_stations(bytes)?;
    let mut sequence_start = vec![0];
    for count in numbers(reader.bytes()?) {
        sequence_start.push(sequence_start[sequence_start.len() - 1] + count as u32);
    }
    sequence_start.shrink_to_fit();
    let sequence_stops = sequence_start[sequence_start.len() - 1] as usize;
    let sequence_stations = sequence_stations(reader.bytes()?, sequence_stops, stations.len())?;
    let trip_sequence = reader.bytes()?;
    let differences = reader.bytes()?;
    let profile_codes = reader.bytes()?;
    let trip_base = reader.bytes()?;
    let Profiles { starts: profile_start, trip_profile, event_count } =
        profiles(&sequence_start, trip_sequence, profile_codes, differences)?;
    let no_boarding = reader.longs()?;
    let no_alighting = reader.longs()?;
    let day_patterns = PackedDays {
        first_words: reader.bytes()?,
        word_counts: reader.bytes()?,
        words: reader.longs()?,
        every_day_patterns: reader.bytes()?,
    };
    let trip_day_pattern = reader.bytes()?;
    let trip_quality = reader.bytes()?;
    let regular_departure = regular_departures(reader.bytes()?, event_count);
    let change_minutes = reader.bytes()?;
    let check_in_minutes = reader.bytes()?;
    let check_in = events(reader.bytes()?, event_count);
    let feed_trips = numbers(reader.bytes()?).map(|trip| trip as u32);
    let feed_ends = feed_trips.zip(numbers(reader.bytes()?).map(|day| day as i32)).collect();
    reader.check_all_read()?;
    if change_minutes.len() != stations.len() || check_in_minutes.len() != stations.len() {
        return Err("Not a change time for each station".to_string());
    }
    let pattern_count = VarInts::new(day_patterns.first_words).count();
    if VarInts::new(day_patterns.word_counts).count() != pattern_count {
        return Err("Not as many of each number as there are day patterns".to_string());
    }
    if trip_day_pattern.as_chunks().0.iter().any(|&pattern| usize::from(u16::from_le_bytes(pattern)) >= pattern_count) {
        return Err("A trip names unknown days".to_string());
    }
    if [trip_sequence, profile_codes, trip_base].iter().any(|codes| VarInts::new(codes).count() != trip_quality.len())
        || trip_day_pattern.len() != 2 * trip_quality.len()
    {
        return Err("Not as many of each number as there are trips".to_string());
    }
    Ok(PackedTrips {
        station_count: stations.len(),
        event_count,
        sequence_start,
        sequence_stations,
        trip_sequence,
        profile_start,
        differences,
        trip_profile,
        trip_base,
        no_boarding,
        no_alighting,
        regular_departure,
        change_minutes,
        check_in_minutes,
        check_in,
        cities: stations.cities()?,
        day_patterns,
        trip_day_pattern,
        trip_quality,
        feed_ends,
    })
}

impl Source for PackedTrips<'_> {
    fn station_count(&self) -> usize {
        self.station_count
    }

    fn trips(&self) -> impl Iterator<Item = SourceTrip> {
        let mut sequences = NewOrKnown::new(self.trip_sequence);
        let mut bases = VarInts::new(self.trip_base);
        let (mut next_event, mut base) = (0, 0);
        self.trip_quality.iter().enumerate().map(move |(index, &quality)| {
            let sequence = sequences.next().expect("read before") as usize;
            let profile = self.trip_profile[index];
            base += time_difference(bases.next().expect("counted before") as u32);
            let stops = self.sequence(sequence);
            let first_event = next_event;
            next_event += stops.len();
            SourceTrip {
                index,
                first_event,
                stop_count: stops.len(),
                sequence,
                first_sequence_stop: stops.start,
                day_pattern: usize::from(self.trip_day_pattern[2 * index])
                    | usize::from(self.trip_day_pattern[2 * index + 1]) << 8,
                quality,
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
        self.sequence_stations[sequence_stop]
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
            if code == NO_TIME_CODE {
                return NO_LEG;
            }
            let difference = time_difference(code - 1);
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
            regular: window_of(&self.regular_departure, trip.first_event),
            check_in: window_of(&self.check_in, trip.first_event),
        }
    }

    fn change_minutes(&self, station: usize) -> u8 {
        self.change_minutes[station]
    }

    fn check_in_minutes(&self, station: usize) -> u8 {
        self.check_in_minutes[station]
    }

    fn cities(&self) -> impl Iterator<Item = Vec<u32>> {
        self.cities.iter().cloned()
    }

    fn day_patterns(&self) -> impl Iterator<Item = ServiceDays> {
        let days = &self.day_patterns;
        // Ascending
        let mut every_day = numbers(days.every_day_patterns).peekable();
        let mut word_start = 0;
        numbers(days.first_words).zip(numbers(days.word_counts)).enumerate().map(move |(pattern, (first_word, count))| {
            let words = word_start..word_start + count as usize;
            word_start = words.end;
            if every_day.next_if_eq(&(pattern as u64)).is_some() {
                return ServiceDays::every_day();
            }
            ServiceDays::new(unzigzag(first_word), words.map(|word| days.words.word(word)).collect())
        })
    }

    fn feed_ends(&self) -> impl Iterator<Item = (u32, i32)> {
        self.feed_ends.iter().copied()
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
            ids: FrontCoded::read(reader)?,
            names: PackedStrings::read(reader)?,
            countries: PackedStrings::read(reader)?,
            latitudes: reader.bytes()?,
            longitudes: reader.bytes()?,
            city_ids: PackedStrings::read(reader)?,
            city_sizes: reader.bytes()?,
            city_stations: reader.bytes()?,
            count: 0,
        };
        let count = stations.latitudes.len() / COORDINATE_BYTES;
        let texts = [stations.ids.len(), stations.ids.rests.len(), stations.names.len(), stations.countries.len()];
        if texts.iter().any(|&length| length != count)
            || stations.longitudes.len() != stations.latitudes.len()
        {
            return Err("Not a name and place for each station".to_string());
        }
        Ok(Stations { count, ..stations })
    }

    pub fn len(&self) -> usize {
        self.count
    }

    /// The number of the first station with the ID, or of the city, which are numbered on after the stations.
    pub fn index_of(&self, id: &str) -> Option<usize> {
        let mut ids = self.ids.clone();
        let mut city_ids = self.city_ids.clone();
        (0..self.count).position(|_| ids.next().is_ok_and(|next| next == id)).or_else(|| {
            let city = (0..city_ids.len()).position(|_| city_ids.next().is_ok_and(|next| next == id))?;
            Some(self.count + city)
        })
    }

    /// The stations of each city.
    fn cities(&self) -> Result<Vec<Vec<u32>>, String> {
        let mut stations = numbers(self.city_stations).map(|station| station as u32);
        let cities: Vec<Vec<u32>> =
            numbers(self.city_sizes).map(|size| stations.by_ref().take(size as usize).collect()).collect();
        let is_known = |&station: &u32| (station as usize) < self.count;
        if cities.len() != self.city_ids.len() || !cities.iter().flatten().all(is_known) {
            return Err("A city names an unknown station".to_string());
        }
        Ok(cities)
    }

    /// How much text the stations have.
    pub fn text_bytes(&self) -> usize {
        self.ids.bytes() + self.names.bytes() + self.countries.bytes()
    }

    pub fn iter(&self) -> impl Iterator<Item = Result<Station<'a>, String>> {
        let (mut ids, mut names, mut countries) = (self.ids.clone(), self.names.clone(), self.countries.clone());
        (0..self.count).map(move |index| {
            Ok(Station {
                id: ids.next()?.to_string(),
                name: Some(names.next()?).filter(|name| !name.is_empty()),
                country: Some(countries.next()?).filter(|country| !country.is_empty()),
                latitude: self.coordinate(self.latitudes, index),
                longitude: self.coordinate(self.longitudes, index),
            })
        })
    }

    /// The station's float, NaN where it has none.
    fn coordinate(&self, lowest_bytes_first: &[u8], station: usize) -> Option<f64> {
        let bytes = std::array::from_fn(|byte| lowest_bytes_first[byte * self.count + station]);
        Some(f64::from(f32::from_le_bytes(bytes))).filter(|degrees| !degrees.is_nan())
    }
}

fn numbers(bytes: &[u8]) -> impl Iterator<Item = u64> {
    let mut numbers = VarInts::new(bytes);
    std::iter::from_fn(move || numbers.next().ok())
}

/// The sequences' stations, each given as its place among the neighbours of the one before: those it was next to so
/// far, in the order met. Else as their count plus the difference to the one before. The sequences run on, the first
/// stop after station 0.
#[inline(never)]
pub(crate) fn sequence_stations(codes: &[u8], count: usize, station_count: usize) -> Result<Vec<u32>, String> {
    let mut codes = VarInts::new(codes);
    let mut stations = Vec::with_capacity(count);
    let mut neighbours = vec![Vec::new(); station_count];
    let mut before = 0;
    for _ in 0..count {
        let code = codes.next()? as usize;
        let known: &[u32] = neighbours.get(before as usize).ok_or("A stop sequence in a file without stations")?;
        let station = match known.get(code) {
            Some(&station) => station,
            None => {
                let station = before as i32 + unzigzag((code - known.len()) as u64);
                if !(0..station_count as i32).contains(&station) {
                    return Err("A stop sequence names an unknown station".to_string());
                }
                // Neighbours from now on, both ways
                neighbours[before as usize].push(station as u32);
                let back = &mut neighbours[station as usize];
                if !back.contains(&before) {
                    back.push(before);
                }
                station as u32
            }
        };
        before = station;
        stations.push(station);
    }
    codes.check_all_read()?;
    Ok(stations)
}

/// Every event's bit but those of the rare departures, each given as the distance to the one before.
fn regular_departures(rare_distances: &[u8], event_count: usize) -> Vec<u64> {
    events(rare_distances, event_count).into_iter().map(|word| !word).collect()
}

/// A bit per event, set for those given, each as the distance to the one before.
fn events(distances: &[u8], event_count: usize) -> Vec<u64> {
    let mut events = vec![0u64; event_count.div_ceil(64)];
    let mut event = 0;
    for distance in numbers(distances) {
        event += distance as usize;
        if let Some(word) = events.get_mut(event / 64) {
            *word |= 1 << (event % 64);
        }
    }
    events
}

pub(crate) struct Profiles {
    // Per profile the byte its differences start at << 1 | whether it has every time a trip can have
    pub(crate) starts: Vec<u32>,
    pub(crate) trip_profile: Vec<u32>,
    // How many events the trips have
    event_count: usize,
}

/// The trips' profiles, numbered as first used. A trip's code is 0 for the next new one; 1 + i for the i-th of the
/// profiles its stop sequence's trips ran last, the last one first; else [`RECENT_PROFILES`] + how far it is below the
/// next new one. Fails if a trip names an unknown stop sequence or profile, or the differences don't match the trips.
/// A profile has the stops of its first trip.
pub(crate) fn profiles(sequence_start: &[u32], trip_sequence: &[u8], codes: &[u8], differences: &[u8])
            -> Result<Profiles, String> {
    let mut sequences = NewOrKnown::new(trip_sequence);
    // An empty place names no profile
    let mut recent = vec![[u32::MAX; RECENT_PROFILES]; sequence_start.len() - 1];
    // Each new profile is a 0
    let mut starts = Vec::with_capacity(codes.iter().filter(|&&byte| byte == 0).count());
    let mut codes = VarInts::new(codes);
    let mut trip_profile = Vec::with_capacity(codes.count());
    let (mut at, mut event_count) = (0, 0);
    while sequences.has_next() {
        let sequence = sequences.next()? as usize;
        let recent = recent.get_mut(sequence).ok_or("A trip names an unknown stop sequence")?;
        let stops = (sequence_start[sequence + 1] - sequence_start[sequence]) as usize;
        event_count += stops;
        let code = codes.next()? as usize;
        // Its place in the list, or else the last one, which drops out
        let place = code.wrapping_sub(1).min(RECENT_PROFILES - 1);
        let profile = match code {
            0 => starts.len(),
            1..=RECENT_PROFILES => recent[place] as usize,
            _ => starts.len().wrapping_sub(code - RECENT_PROFILES),
        };
        recent[..=place].rotate_right(1);
        recent[0] = profile as u32;
        if code == 0 {
            starts.push(profile_start(&mut at, 2 * stops, differences)?);
        } else if profile >= starts.len() {
            return Err("A trip names an unknown time profile".to_string());
        }
        trip_profile.push(profile as u32);
    }
    if at != differences.len() {
        return Err(format!("{} bytes of numbers left", differences.len() - at));
    }
    Ok(Profiles { starts, trip_profile, event_count })
}

/// One profile's, moving on to the next. A function of its own, so that the browser soon compiles it well.
#[inline(never)]
fn profile_start(at: &mut usize, count: usize, differences: &[u8]) -> Result<u32, String> {
    let start = *at;
    let mut whole = true;
    for i in 0..count {
        let has_time = differences.get(*at).is_some_and(|&byte| u32::from(byte) != NO_TIME_CODE);
        whole &= i == 0 || has_time != (i == count - 1);
        while *differences.get(*at).ok_or("Numbers end inside one")? & 0x80 != 0 {
            *at += 1;
        }
        *at += 1;
    }
    Ok((start as u32) << 1 | u32::from(whole))
}

/// A coded difference in seconds: whole minutes are an even number, seconds an odd one.
#[inline(always)]
pub(crate) fn time_difference(code: u32) -> i32 {
    let difference = unzigzag(u64::from(code >> 1));
    if code & 1 == 0 { difference.wrapping_mul(SECONDS_PER_MINUTE) } else { difference }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn even_differences_are_minutes_and_odd_ones_seconds() {
        assert_eq!([0, 2, 4, 1, 3, 21].map(time_difference), [0, -60, 60, 0, -1, 5]);
    }

    #[test]
    fn departures_are_regular_but_those_listed_by_their_distance() {
        assert_eq!(regular_departures(&[], 65), [!0, !0]);
        assert_eq!(regular_departures(&[2, 62, 1], 66), [!0 & !(1 << 2), !0 & !(1 << 0) & !(1 << 1)]);
    }
}
