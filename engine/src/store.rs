//! The search's timetable in flat arrays (Java's `TimetableStore`, `StationCounts`).
//!
//! A trip's stops are events `trip_first_event[trip]` up to `trip_first_event[trip + 1]`. Event e leaves its station at
//! `ev_dep_sec[e]` towards event e + 1, or has no leg there ([`NO_LEG`]); it arrives at `ev_arr_sec[e]`, [`NO_LEG`] on
//! the first stop and after a missing leg. A station's departures are positions `dep_start[station]` up to
//! `dep_start[station + 1]`, by departure time, equal times in event order.

use crate::days::{DayPatterns, Mode, ServiceDays, is_estimated};
use crate::time::diff_minutes;

/// Departure or arrival seconds of an event without a leg there.
pub const NO_LEG: i32 = -1;
/// Leg minutes of an event a ride may not board at, and through minutes of one it may not leave.
pub const RIDE_ENDS: u16 = u16::MAX;

/// What the store is made of, as the browser file gives it.
pub struct Parts {
    pub station_count: usize,
    pub trip_first_event: Vec<i32>,
    pub ev_station: Vec<i32>,
    pub ev_dep_sec: Vec<i32>,
    pub ev_arr_sec: Vec<i32>,
    /// Bits per event: passengers may not board there, or not leave the trip there.
    pub no_boarding: Vec<u64>,
    pub no_alighting: Vec<u64>,
    pub day_patterns: DayPatterns,
    pub trip_day_pattern: Vec<i32>,
    pub trip_quality: Vec<u8>,
    pub regular_departure: Vec<u64>,
}

pub struct Store {
    station_count: usize,
    trip_first_event: Vec<i32>,
    ev_trip: Vec<i32>,
    ev_station: Vec<i32>,
    ev_dep_sec: Vec<i32>,
    ev_arr_sec: Vec<i32>,
    no_boarding: Vec<u64>,
    no_alighting: Vec<u64>,
    pub day_patterns: DayPatterns,
    trip_day_pattern: Vec<i32>,
    trip_quality: Vec<u8>,
    dep_start: Vec<i32>,
    dep_sec: Vec<i32>,
    dep_event: Vec<i32>,
    regular_departure: Vec<u64>,
    next_station_count: Vec<i32>,
    leg_minutes: Vec<u16>,
    through_minutes: Vec<u16>,
    has_twin: Vec<u64>,
    networks: Networks,
}

impl Store {
    pub fn new(parts: Parts) -> Result<Store, String> {
        let event_count = parts.ev_station.len();
        let mut ev_trip = vec![0; event_count];
        for trip in 0..parts.trip_first_event.len() - 1 {
            ev_trip[parts.trip_first_event[trip] as usize..parts.trip_first_event[trip + 1] as usize].fill(trip as i32);
        }
        let (dep_start, dep_sec, dep_event) = departures(parts.station_count, &parts.ev_station, &parts.ev_dep_sec);
        let mut store = Store {
            station_count: parts.station_count,
            trip_first_event: parts.trip_first_event,
            ev_trip,
            ev_station: parts.ev_station,
            ev_dep_sec: parts.ev_dep_sec,
            ev_arr_sec: parts.ev_arr_sec,
            no_boarding: parts.no_boarding,
            no_alighting: parts.no_alighting,
            day_patterns: parts.day_patterns,
            trip_day_pattern: parts.trip_day_pattern,
            trip_quality: parts.trip_quality,
            dep_start,
            dep_sec,
            dep_event,
            regular_departure: parts.regular_departure,
            next_station_count: Vec::new(),
            leg_minutes: Vec::new(),
            through_minutes: Vec::new(),
            has_twin: Vec::new(),
            networks: Networks::default(),
        };
        store.fill_ride_minutes()?;
        store.has_twin = store.twins();
        store.next_station_count = store.live_next_station_counts();
        store.networks = Networks::build(&store);
        Ok(store)
    }

    pub fn station_count(&self) -> usize {
        self.station_count
    }

    pub fn trip_count(&self) -> usize {
        self.trip_first_event.len() - 1
    }

    pub fn event_count(&self) -> usize {
        self.ev_station.len()
    }

    pub fn first_event(&self, trip: usize) -> usize {
        self.trip_first_event[trip] as usize
    }

    /// One past the trip's last event.
    pub fn end_event(&self, trip: usize) -> usize {
        self.trip_first_event[trip + 1] as usize
    }

    pub fn trip_of(&self, event: usize) -> usize {
        self.ev_trip[event] as usize
    }

    pub fn station(&self, event: usize) -> usize {
        self.ev_station[event] as usize
    }

    pub fn departure_seconds(&self, event: usize) -> i32 {
        self.ev_dep_sec[event]
    }

    pub fn arrival_seconds(&self, event: usize) -> i32 {
        self.ev_arr_sec[event]
    }

    pub fn may_board(&self, event: usize) -> bool {
        !bit(&self.no_boarding, event)
    }

    pub fn may_alight(&self, event: usize) -> bool {
        !bit(&self.no_alighting, event)
    }

    fn has_leg(&self, event: usize) -> bool {
        self.ev_dep_sec[event] != NO_LEG
    }

    /// Minutes from leaving this event to arriving at the trip's next one, at least 0.
    fn leg_minutes_of(&self, event: usize) -> i32 {
        diff_minutes(self.ev_dep_sec[event], self.ev_arr_sec[event + 1]).max(0)
    }

    fn dwell_minutes(&self, event: usize) -> i32 {
        diff_minutes(self.ev_arr_sec[event], self.ev_dep_sec[event]).max(0)
    }

    /// Minutes a ride boarded at `board_event` adds over the leg leaving `leg_event`: the dwell before it, unless it
    /// boards there, and the leg's run time.
    pub fn ride_leg_minutes(&self, board_event: usize, leg_event: usize) -> i32 {
        let minutes = if leg_event > board_event { self.through_minutes[leg_event] } else { self.leg_minutes[leg_event] };
        if minutes != RIDE_ENDS {
            return i32::from(minutes);
        }
        let dwell = if leg_event > board_event { self.dwell_minutes(leg_event) } else { 0 };
        dwell + self.leg_minutes_of(leg_event)
    }

    /// The leg's minutes, or [`RIDE_ENDS`] if no ride may start at the event: passengers may not board there, or no
    /// ride may leave it.
    pub fn board_leg_minutes(&self, event: usize) -> u16 {
        self.leg_minutes[event]
    }

    /// What riding through the event adds: its dwell and the leg leaving it, or [`RIDE_ENDS`].
    pub fn through_minutes(&self, event: usize) -> u16 {
        self.through_minutes[event]
    }

    fn fill_ride_minutes(&mut self) -> Result<(), String> {
        let count = self.event_count();
        self.leg_minutes = vec![RIDE_ENDS; count];
        self.through_minutes = vec![RIDE_ENDS; count];
        for event in 0..count {
            if !self.has_leg(event) || !self.is_regular_departure(event) {
                continue;
            }
            let leg = self.leg_minutes_of(event);
            // A dwell needs an arrival: the first stop and a stop after a missing leg have none
            let dwell = if self.ev_arr_sec[event] == NO_LEG { 0 } else { self.dwell_minutes(event) };
            if self.may_board(event) {
                self.leg_minutes[event] = packed_minutes(leg)?;
            }
            self.through_minutes[event] = packed_minutes(leg + dwell)?;
        }
        Ok(())
    }

    /// Whether the trip may be ridden away from this event: all trips leaving there at that time run often enough.
    fn is_regular_departure(&self, event: usize) -> bool {
        bit(&self.regular_departure, event)
    }

    pub fn day_pattern(&self, trip: usize) -> usize {
        self.trip_day_pattern[trip] as usize
    }

    pub fn rides_in(&self, mode: Mode, trip: usize) -> bool {
        mode.rides(self.trip_quality[trip])
    }

    pub fn is_estimated(&self, trip: usize) -> bool {
        is_estimated(self.trip_quality[trip])
    }

    /// How many stations the station's live trips run to without a stop between.
    pub fn next_station_count(&self, station: usize) -> i32 {
        self.next_station_count[station]
    }

    pub fn departures_start(&self, station: usize) -> usize {
        self.dep_start[station] as usize
    }

    pub fn departures_end(&self, station: usize) -> usize {
        self.dep_start[station + 1] as usize
    }

    pub fn departure_seconds_at(&self, position: usize) -> i32 {
        self.dep_sec[position]
    }

    pub fn departure_event_at(&self, position: usize) -> usize {
        self.dep_event[position] as usize
    }

    /// The connected network of the station's trips, which a search from it never leaves.
    pub fn network_of(&self, station: usize) -> Network {
        self.networks.of(station)
    }

    pub fn network_trips(&self) -> &[i32] {
        &self.networks.trips
    }

    /// The position of the station's first departure at or after the time.
    pub fn first_departure_at(&self, station: usize, departure_seconds: i32) -> usize {
        let (low, high) = (self.departures_start(station), self.departures_end(station));
        low + self.dep_sec[low..high].partition_point(|&seconds| seconds < departure_seconds)
    }

    /// The days of a ride from board to alight event: those of its trip and of the trip's twins on it.
    pub fn ride_days(&self, board_event: usize, alight_event: usize) -> ServiceDays {
        let days = self.day_patterns.days(self.day_pattern(self.trip_of(board_event))).clone();
        self.twin_patterns(board_event, alight_event)
            .fold(days, |days, pattern| days.union(self.day_patterns.days(pattern)))
    }

    /// [`Self::ride_days`] as [`ServiceDays::dates_from`] a day on, given each day pattern's: not for a ride on a trip
    /// that runs on every day.
    pub fn ride_dates(&self, board_event: usize, alight_event: usize, pattern_dates: &[u64]) -> u64 {
        let dates = pattern_dates[self.day_pattern(self.trip_of(board_event))];
        self.twin_patterns(board_event, alight_event).fold(dates, |dates, pattern| dates | pattern_dates[pattern])
    }

    /// The day pattern of every trip that leaves the board station when the ride does and, at its first later stop
    /// there, reaches the alight station when the ride does, if passengers may board and leave it there.
    fn twin_patterns(&self, board_event: usize, alight_event: usize) -> impl Iterator<Item = usize> + '_ {
        let departure = self.ev_dep_sec[board_event];
        let positions = if self.has_twin[board_event / 64] & 1 << (board_event % 64) == 0 {
            0..0
        } else {
            let board_station = self.station(board_event);
            self.first_departure_at(board_station, departure)..self.departures_end(board_station)
        };
        let (alight_station, arrival) = (self.station(alight_event), self.ev_arr_sec[alight_event]);
        positions
            .take_while(move |&position| self.dep_sec[position] == departure)
            .map(|position| self.departure_event_at(position))
            .filter(move |&twin| self.may_board(twin) && self.arrives_like(twin, alight_station, arrival))
            .map(|twin| self.day_pattern(self.trip_of(twin)))
    }

    fn arrives_like(&self, departure_event: usize, station: usize, arrival_seconds: i32) -> bool {
        let end = self.end_event(self.trip_of(departure_event));
        let mut event = departure_event + 1;
        while event < end && self.has_leg(event - 1) {
            if self.station(event) == station {
                return self.ev_arr_sec[event] == arrival_seconds && self.may_alight(event);
            }
            event += 1;
        }
        false
    }

    /// Events whose station has another departure at the same second, so they may have twins.
    fn twins(&self) -> Vec<u64> {
        let mut twins = vec![0u64; self.event_count().div_ceil(64)];
        for position in 0..self.dep_event.len().saturating_sub(1) {
            let (event, next) = (self.dep_event[position] as usize, self.dep_event[position + 1] as usize);
            if self.dep_sec[position] != self.dep_sec[position + 1] || self.ev_station[event] != self.ev_station[next] {
                continue;
            }
            twins[event / 64] |= 1 << (event % 64);
            twins[next / 64] |= 1 << (next % 64);
        }
        twins
    }

    /// Per station, how many stations its live trips run to without a stop between, each counted once; only over the
    /// departures passengers may board.
    fn live_next_station_counts(&self) -> Vec<i32> {
        let mut counts = vec![0; self.station_count];
        let mut counted_by = vec![usize::MAX; self.station_count];
        for station in 0..self.station_count {
            for position in self.departures_start(station)..self.departures_end(station) {
                let event = self.departure_event_at(position);
                if !self.rides_in(Mode::Live, self.trip_of(event)) || !self.may_board(event) {
                    continue;
                }
                let next = self.station(event + 1);
                if counted_by[next] == station {
                    continue;
                }
                counted_by[next] = station;
                counts[station] += 1;
            }
        }
        counts
    }
}

fn bit(words: &[u64], index: usize) -> bool {
    words.get(index / 64).is_some_and(|word| word & 1 << (index % 64) != 0)
}

/// A search's durations as u16 in the arrays that hold millions of them; a longer journey fails fast.
pub fn packed_minutes(minutes: i32) -> Result<u16, String> {
    u16::try_from(minutes)
        .ok()
        .filter(|&packed| packed != u16::MAX)
        .ok_or_else(|| format!("Journey too long for the search: {minutes} minutes"))
}

/// Per station its departures by time, equal times by event.
fn departures(station_count: usize, ev_station: &[i32], ev_dep_sec: &[i32]) -> (Vec<i32>, Vec<i32>, Vec<i32>) {
    let mut start = vec![0i32; station_count + 1];
    for event in 0..ev_station.len() {
        if ev_dep_sec[event] != NO_LEG {
            start[ev_station[event] as usize + 1] += 1;
        }
    }
    for station in 0..station_count {
        start[station + 1] += start[station];
    }
    let mut keys = vec![0i64; start[station_count] as usize];
    let mut next = start.clone();
    for event in 0..ev_station.len() {
        if ev_dep_sec[event] == NO_LEG {
            continue;
        }
        let station = ev_station[event] as usize;
        keys[next[station] as usize] = i64::from(ev_dep_sec[event]) << 32 | event as i64;
        next[station] += 1;
    }
    for station in 0..station_count {
        keys[start[station] as usize..start[station + 1] as usize].sort_unstable();
    }
    let seconds = keys.iter().map(|key| (key >> 32) as i32).collect();
    let events = keys.iter().map(|key| (key & 0xffff_ffff) as i32).collect();
    (start, seconds, events)
}

/// A connected network: its trips, positions `first_trip` up to `end_trip` of the shared trips array, and the range
/// of station indexes its stations lie in, and whether a trip of it has no calendar, so runs on every day.
#[derive(Clone, Copy, Debug, Default)]
pub struct Network {
    pub first_trip: usize,
    pub end_trip: usize,
    pub first_station: usize,
    pub end_station: usize,
    pub runs_every_day: bool,
}

impl Network {
    pub fn trip_count(&self) -> usize {
        self.end_trip - self.first_trip
    }
}

/// The connected networks: sets of stations that trips connect, with their trips.
#[derive(Default)]
struct Networks {
    station_network: Vec<i32>,
    networks: Vec<Network>,
    trips: Vec<i32>,
}

const NO_NETWORK: i32 = -1;

impl Networks {
    /// Union-find over the stations each trip stops at. A station no trip stops at is in no network.
    fn build(store: &Store) -> Networks {
        let station_count = store.station_count;
        let mut parent: Vec<usize> = (0..station_count).collect();
        let mut stopped = vec![false; station_count];
        for trip in 0..store.trip_count() {
            let mut root: Option<usize> = None;
            for event in store.first_event(trip)..store.end_event(trip) {
                let station = store.station(event);
                stopped[station] = true;
                let other = find(&mut parent, station);
                match root {
                    Some(current) if current != other => {
                        parent[current.max(other)] = current.min(other);
                        root = Some(current.min(other));
                    }
                    _ => root = Some(other),
                }
            }
        }
        let mut station_network = vec![NO_NETWORK; station_count];
        let mut network_of_root = vec![NO_NETWORK; station_count];
        let mut count = 0;
        for station in 0..station_count {
            if !stopped[station] {
                continue;
            }
            let root = find(&mut parent, station);
            if network_of_root[root] == NO_NETWORK {
                network_of_root[root] = count;
                count += 1;
            }
            station_network[station] = network_of_root[root];
        }
        let (networks, trips) = networks(store, &station_network, count as usize);
        Networks { station_network, networks, trips }
    }

    fn of(&self, station: usize) -> Network {
        match self.station_network[station] {
            NO_NETWORK => Network::default(),
            network => self.networks[network as usize],
        }
    }
}

fn networks(store: &Store, station_network: &[i32], count: usize) -> (Vec<Network>, Vec<i32>) {
    let mut trip_start = vec![0usize; count + 1];
    let mut first_station = vec![usize::MAX; count];
    let mut end_station = vec![0usize; count];
    for (station, &network) in station_network.iter().enumerate() {
        if network == NO_NETWORK {
            continue;
        }
        first_station[network as usize] = first_station[network as usize].min(station);
        end_station[network as usize] = station + 1;
    }
    let network_of = |trip: usize| station_network[store.station(store.first_event(trip))] as usize;
    let has_stops = |trip: usize| store.end_event(trip) > store.first_event(trip);
    for trip in (0..store.trip_count()).filter(|&trip| has_stops(trip)) {
        trip_start[network_of(trip) + 1] += 1;
    }
    for network in 0..count {
        trip_start[network + 1] += trip_start[network];
    }
    let mut trips = vec![0i32; trip_start[count]];
    let mut next = trip_start[..count].to_vec();
    for trip in (0..store.trip_count()).filter(|&trip| has_stops(trip)) {
        let network = network_of(trip);
        trips[next[network]] = trip as i32;
        next[network] += 1;
    }
    let without_calendar = |&trip: &i32| store.day_patterns.days(store.day_pattern(trip as usize)).is_every_day();
    let networks = (0..count)
        .map(|network| Network {
            first_trip: trip_start[network],
            end_trip: trip_start[network + 1],
            first_station: first_station[network],
            end_station: end_station[network],
            runs_every_day: trips[trip_start[network]..trip_start[network + 1]].iter().any(without_calendar),
        })
        .collect();
    (networks, trips)
}

fn find(parent: &mut [usize], station: usize) -> usize {
    let mut root = station;
    while parent[root] != root {
        root = parent[root];
    }
    let mut current = station;
    while parent[current] != root {
        let next = parent[current];
        parent[current] = root;
        current = next;
    }
    root
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Trip 0 runs from station 0 to 1, trip 1 from station 2 to 3, and trip 2 from station 1 to 4, every day.
    fn two_networks() -> Store {
        Store::new(Parts {
            station_count: 5,
            trip_first_event: vec![0, 2, 4, 6],
            ev_station: vec![0, 1, 2, 3, 1, 4],
            ev_dep_sec: vec![28_800, NO_LEG, 28_800, NO_LEG, 36_000, NO_LEG],
            ev_arr_sec: vec![NO_LEG, 32_400, NO_LEG, 32_400, NO_LEG, 39_600],
            no_boarding: vec![0],
            no_alighting: vec![0],
            day_patterns: DayPatterns::new(vec![ServiceDays::every_day()]),
            trip_day_pattern: vec![0; 3],
            trip_quality: vec![0; 3],
            regular_departure: vec![u64::MAX],
        })
        .unwrap()
    }

    #[test]
    fn trips_that_share_no_station_are_separate_networks_and_a_shared_station_joins_them() {
        let store = two_networks();
        let (first, second) = (store.network_of(0), store.network_of(2));

        assert_eq!(first.trip_count() + second.trip_count(), store.trip_count());
        assert_eq!(second.trip_count(), 1);
        assert_eq!((first.first_station, first.end_station), (0, 5));
        assert_eq!(store.network_of(4).first_trip, first.first_trip);
        assert_ne!(first.first_trip, second.first_trip);
    }

    #[test]
    fn durations_below_the_limit_keep_their_value() {
        assert_eq!(packed_minutes(0), Ok(0));
        assert_eq!(packed_minutes(i32::from(u16::MAX) - 1), Ok(u16::MAX - 1));
    }

    #[test]
    fn a_journey_too_long_to_pack_fails_instead_of_wrapping_around() {
        assert!(packed_minutes(i32::from(u16::MAX)).is_err());
        assert!(packed_minutes(-1).is_err());
    }
}
