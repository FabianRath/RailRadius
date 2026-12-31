//! The server's timetable store as a source: its columns, copied from Java, with a trip's events in a row.

use std::collections::HashMap;
use std::ops::Range;

use super::build::{Source, SourceTrip, StopBits, Times, window_of};
use crate::days::ServiceDays;

/// The store's columns: trip `t` has the events `trip_first_event[t]` up to `trip_first_event[t + 1]`, each with its
/// station and departure and arrival seconds ([`crate::time::NO_LEG`] without one), and bits per event. Each station
/// has the least minutes of a change there, and of one onto its departures with check-in.
#[cfg_attr(test, derive(Default))]
pub struct Columns {
    pub station_count: usize,
    pub trip_first_event: Vec<i32>,
    pub ev_station: Vec<i32>,
    pub ev_dep_sec: Vec<i32>,
    pub ev_arr_sec: Vec<i32>,
    pub no_boarding: Vec<u64>,
    pub no_alighting: Vec<u64>,
    // The distinct running days, and per trip which of them
    pub day_patterns: Vec<ServiceDays>,
    pub trip_day_pattern: Vec<i32>,
    pub trip_quality: Vec<u8>,
    // Departures that run regularly
    pub regular_departure: Vec<u64>,
    pub change_minutes: Vec<u8>,
    pub check_in_minutes: Vec<u8>,
    // Departures with check-in
    pub check_in: Vec<u64>,
    // Where each city's stations start, one more for the end, and all cities' stations
    pub city_start: Vec<i32>,
    pub city_stations: Vec<i32>,
    // The first trip of each run of a feed's trips, and the epoch day its timetable ends on
    pub feed_first_trip: Vec<i32>,
    pub feed_last_day: Vec<i32>,
}

/// The columns with each stop sequence once.
pub struct ColumnsSource<'a> {
    columns: &'a Columns,
    trip_sequence: Vec<u32>,
    // Where each sequence's stops start, one more for the end, and their stations
    sequence_start: Vec<u32>,
    stations: Vec<u32>,
}

impl ColumnsSource<'_> {
    pub fn new(columns: &Columns) -> ColumnsSource<'_> {
        let mut known: HashMap<&[i32], u32> = HashMap::new();
        let mut source = ColumnsSource {
            columns,
            trip_sequence: Vec::with_capacity(columns.trip_quality.len()),
            sequence_start: vec![0],
            stations: Vec::new(),
        };
        for trip in 0..columns.trip_quality.len() {
            let stations = &columns.ev_station[columns.events(trip)];
            let sequence = *known.entry(stations).or_insert_with(|| {
                source.stations.extend(stations.iter().map(|&station| station as u32));
                source.sequence_start.push(source.stations.len() as u32);
                source.sequence_start.len() as u32 - 2
            });
            source.trip_sequence.push(sequence);
        }
        source
    }
}

impl Columns {
    fn events(&self, trip: usize) -> Range<usize> {
        self.trip_first_event[trip] as usize..self.trip_first_event[trip + 1] as usize
    }
}

impl Source for ColumnsSource<'_> {
    fn station_count(&self) -> usize {
        self.columns.station_count
    }

    fn trips(&self) -> impl Iterator<Item = SourceTrip> {
        (0..self.trip_sequence.len()).map(|trip| {
            let events = self.columns.events(trip);
            let sequence = self.trip_sequence[trip] as usize;
            SourceTrip {
                index: trip,
                first_event: events.start,
                stop_count: events.len(),
                sequence,
                first_sequence_stop: self.sequence_start[sequence] as usize,
                day_pattern: self.columns.trip_day_pattern[trip] as usize,
                quality: self.columns.trip_quality[trip],
                profile: 0,
                base: 0,
                whole: false,
            }
        })
    }

    fn sequence_count(&self) -> usize {
        self.sequence_start.len() - 1
    }

    fn sequence(&self, sequence: usize) -> Range<usize> {
        self.sequence_start[sequence] as usize..self.sequence_start[sequence + 1] as usize
    }

    fn station_at(&self, sequence_stop: usize) -> u32 {
        self.stations[sequence_stop]
    }

    fn times(&self, trip: &SourceTrip, times: &mut Times) {
        let events = self.columns.events(trip.index);
        times.set(&self.columns.ev_arr_sec[events.clone()], &self.columns.ev_dep_sec[events]);
    }

    fn stops(&self, trip: &SourceTrip) -> StopBits {
        StopBits {
            no_boarding: window_of(&self.columns.no_boarding, trip.first_event),
            no_alighting: window_of(&self.columns.no_alighting, trip.first_event),
            regular: window_of(&self.columns.regular_departure, trip.first_event),
            check_in: window_of(&self.columns.check_in, trip.first_event),
        }
    }

    fn change_minutes(&self, station: usize) -> u8 {
        self.columns.change_minutes.get(station).copied().unwrap_or(0)
    }

    fn check_in_minutes(&self, station: usize) -> u8 {
        self.columns.check_in_minutes.get(station).copied().unwrap_or(0)
    }

    fn cities(&self) -> impl Iterator<Item = Vec<u32>> {
        let Columns { city_start, city_stations, .. } = self.columns;
        city_start.windows(2).map(|ends| {
            city_stations[ends[0] as usize..ends[1] as usize].iter().map(|&station| station as u32).collect()
        })
    }

    fn day_patterns(&self) -> impl Iterator<Item = ServiceDays> {
        self.columns.day_patterns.iter().cloned()
    }

    fn feed_ends(&self) -> impl Iterator<Item = (u32, i32)> {
        let Columns { feed_first_trip, feed_last_day, .. } = self.columns;
        feed_first_trip.iter().map(|&trip| trip as u32).zip(feed_last_day.iter().copied())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn trips_with_the_same_stations_share_a_stop_sequence() {
        let columns = Columns {
            trip_first_event: vec![0, 2, 4, 6],
            ev_station: vec![0, 1, 0, 1, 1, 0],
            trip_quality: vec![0; 3],
            ..Columns::default()
        };
        let source = ColumnsSource::new(&columns);
        assert_eq!(source.sequence_count(), 2);
        assert_eq!(source.trip_sequence, [0, 0, 1]);
    }
}
