//! Per round: the journey minutes below which a boarding or an arrival can still lead to a candidate of some station's
//! result. Upper bounds, worked out backwards over the trips of the start's network, one pass per boarding the round
//! allows from here on; days are not looked at.

use std::ops::Range;
use std::sync::atomic::{AtomicI32, AtomicU16, Ordering::Relaxed};

use super::candidates::StationCandidates;
use super::parallel::Workers;
use crate::store::{Network, RIDE_ENDS, Store};

// Above every journey's minutes and far from overflowing when a trip's legs are taken off it
const UNLIMITED: i32 = i32::MAX / 2;
const NEVER: i32 = i32::MIN / 2;
// More levels cost more passes than their pruning saves on the full data
const MAX_LEVELS: usize = 2;
// A level's passes pay off once the round boards from at least one arrival per this many trips of the network
const TRIPS_PER_ARRIVAL: u64 = 4;
const UNLIMITED_CHAR: u16 = u16::MAX;

pub struct ProductiveLimits {
    // Per event: the board limit there, clamped to u16
    board_limit: Vec<AtomicU16>,
    // Per station: the most minutes with which an arrival there boards something useful
    feed_limit: Vec<i32>,
    // Per station: the most minutes with which an arrival there helps, a candidate there included
    arrival_limit: Vec<i32>,
    threshold: Vec<i32>,
    feeds: Vec<AtomicI32>,
    start_station: usize,
    active: bool,
}

impl ProductiveLimits {
    pub fn new(store: &Store) -> Self {
        let station_count = store.station_count();
        ProductiveLimits {
            board_limit: (0..store.event_count()).map(|_| AtomicU16::new(0)).collect(),
            feed_limit: vec![0; station_count],
            arrival_limit: vec![0; station_count],
            threshold: vec![0; station_count],
            feeds: (0..station_count).map(|_| AtomicI32::new(0)).collect(),
            start_station: 0,
            active: false,
        }
    }

    /// Works out the limits for a round whose boardings are followed by at most `boardings_after` more, from the
    /// candidates' thresholds as they are now. None beyond [`MAX_LEVELS`] or for a round too small to pay for them.
    #[allow(clippy::too_many_arguments)]
    pub fn compute(&mut self, store: &Store, start_station: usize, network: Network, candidates: &StationCandidates,
                   boardings_after: usize, arrivals: usize, workers: Workers) {
        self.active = boardings_after <= MAX_LEVELS
            && arrivals as u64 * TRIPS_PER_ARRIVAL >= (boardings_after as u64 + 1) * network.trip_count() as u64;
        if !self.active {
            return;
        }
        self.start_station = start_station;
        for station in network.first_station..network.end_station {
            let fastest = candidates.fastest_before(station);
            self.threshold[station] = if station == start_station {
                NEVER
            } else if fastest == i32::MAX {
                UNLIMITED
            } else {
                fastest
            };
            self.arrival_limit[station] = self.threshold[station];
        }
        for _ in 0..=boardings_after {
            self.compute_trips(store, network, workers);
            for station in network.first_station..network.end_station {
                let feed = *self.feeds[station].get_mut();
                self.feed_limit[station] = if station == start_station { NEVER } else { feed };
                self.arrival_limit[station] = self.threshold[station].max(self.feed_limit[station]);
            }
        }
    }

    /// Boarding at the event with this many minutes or more leads to no candidate.
    pub fn board_limit(&self, event: usize) -> i32 {
        if !self.active {
            return UNLIMITED;
        }
        match self.board_limit[event].load(Relaxed) {
            UNLIMITED_CHAR => UNLIMITED,
            limit => i32::from(limit),
        }
    }

    /// Arriving at the station with this many minutes or more boards nothing that leads to a candidate.
    pub fn feed_limit(&self, station: usize) -> i32 {
        if self.active { self.feed_limit[station] } else { UNLIMITED }
    }

    /// Backwards over each trip of the start's network: leaving an event, the ride arrives at the next stop after its
    /// leg, where it helps if passengers may leave there, and goes on after its dwell if it may leave the stop.
    fn compute_trips(&mut self, store: &Store, network: Network, workers: Workers) {
        for feed in &mut self.feeds[network.first_station..network.end_station] {
            *feed.get_mut() = NEVER;
        }
        let limits = &*self;
        workers.for_each(workers.ranges(network.trip_count()), |trips| {
            limits.compute_trip_range(store, network.first_trip + trips.start..network.first_trip + trips.end);
        });
    }

    /// Each trip sets its own events' limits; a station's feed is the highest that any trip gives it.
    fn compute_trip_range(&self, store: &Store, positions: Range<usize>) {
        for position in positions.rev() {
            let trip = store.network_trips()[position] as usize;
            let mut through = NEVER;
            for event in (store.first_event(trip)..store.end_event(trip)).rev() {
                let through_minutes = store.through_minutes(event);
                if through_minutes == RIDE_ENDS {
                    self.board_limit[event].store(0, Relaxed);
                    through = NEVER;
                    continue;
                }
                let next_station = store.station(event + 1);
                let arrival_limit = if store.may_alight(event + 1) { self.arrival_limit[next_station] } else { NEVER };
                let limit = arrival_limit.max(through);
                through = limit - i32::from(through_minutes);
                let leg_minutes = store.board_leg_minutes(event);
                if leg_minutes == RIDE_ENDS {
                    self.board_limit[event].store(0, Relaxed);
                    continue;
                }
                let board = limit - i32::from(leg_minutes);
                self.board_limit[event].store(board.clamp(0, i32::from(UNLIMITED_CHAR)) as u16, Relaxed);
                let station = store.station(event);
                if board > self.feeds[station].load(Relaxed) {
                    self.feeds[station].fetch_max(board, Relaxed);
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::days::{DayPatterns, ServiceDays};
    use crate::search::arena::{LabelArena, NONE};
    use crate::store::Parts;
    use crate::time::NO_LEG;

    // Far above every journey: what a limit without any threshold ahead looks like
    const NO_LIMIT: i32 = 1_000_000;
    const MANY_ARRIVALS: usize = 1 << 40;
    const REACHED_FASTEST_MINUTES: i32 = 100;
    const START: usize = 0;
    const REACHED: usize = 1;
    // Events: trip 0 leaves the start towards the reached station, trip 1 towards an unreached one
    const TO_REACHED: usize = 0;
    const TO_UNREACHED: usize = 2;

    /// Trip 0 runs from the start 08:00 to station 1 09:00 and ends there, trip 1 from the start 08:00 to station 2
    /// 09:00, and trip 2 from station 1 10:00 to station 3 11:00, every day.
    fn store() -> Store {
        Store::new(Parts {
            station_count: 4,
            trip_first_event: vec![0, 2, 4, 6],
            ev_station: vec![0, 1, 0, 2, 1, 3],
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

    /// The candidates of a search that reached station 1 in [`REACHED_FASTEST_MINUTES`] and nothing else.
    fn candidates_with_one_reached(store: &Store) -> StationCandidates {
        let mut candidates = StationCandidates::new(store.station_count());
        candidates.clear();
        let mut labels = LabelArena::default();
        candidates.enter(REACHED, 0);
        candidates.add(REACHED, labels.add(0, 0, 1, REACHED_FASTEST_MINUTES, NONE, u64::MAX), &labels);
        candidates
    }

    fn limits(store: &Store, boardings_after: usize, arrivals: usize) -> ProductiveLimits {
        let mut limits = ProductiveLimits::new(store);
        limits.compute(store, START, store.network_of(START), &candidates_with_one_reached(store), boardings_after,
                       arrivals, Workers::new(1));
        limits
    }

    #[test]
    fn a_boarding_may_take_no_more_minutes_than_its_trip_leaves_to_beat_the_fastest_candidate_ahead() {
        let store = store();
        let limits = limits(&store, 0, MANY_ARRIVALS);

        assert_eq!(limits.board_limit(TO_REACHED),
                   REACHED_FASTEST_MINUTES - i32::from(store.board_leg_minutes(TO_REACHED)));
        assert!(limits.board_limit(TO_UNREACHED) > NO_LIMIT);
        assert!(limits.feed_limit(START) < 0);
    }

    #[test]
    fn a_boarding_after_which_another_may_lead_to_an_unreached_station_is_not_limited() {
        let store = store();
        assert!(limits(&store, 1, MANY_ARRIVALS).board_limit(TO_REACHED) > NO_LIMIT);
    }

    #[test]
    fn a_round_too_small_to_pay_for_the_passes_gets_no_limits() {
        let store = store();
        assert!(limits(&store, 0, 0).board_limit(TO_REACHED) > NO_LIMIT);
    }
}
