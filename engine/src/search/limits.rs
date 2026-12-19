//! Per round: the journey minutes below which a boarding or an arrival can still lead to a candidate of some
//! station's result (Java's `ProductiveLimits`). Upper bounds, worked out backwards over the trips of the start's
//! network, one pass per boarding the round allows from here on; days are not looked at.

use super::candidates::StationCandidates;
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
    board_limit: Vec<u16>,
    // Per station: the most minutes with which an arrival there boards something useful
    feed_limit: Vec<i32>,
    // Per station: the most minutes with which an arrival there helps, a candidate there included
    arrival_limit: Vec<i32>,
    threshold: Vec<i32>,
    feeds: Vec<i32>,
    start_station: usize,
    active: bool,
}

impl ProductiveLimits {
    pub fn new(store: &Store) -> Self {
        let station_count = store.station_count();
        ProductiveLimits {
            board_limit: vec![0; store.event_count()],
            feed_limit: vec![0; station_count],
            arrival_limit: vec![0; station_count],
            threshold: vec![0; station_count],
            feeds: vec![0; station_count],
            start_station: 0,
            active: false,
        }
    }

    /// Works out the limits for a round whose boardings are followed by at most `boardings_after` more, from the
    /// candidates' thresholds as they are now. None beyond [`MAX_LEVELS`] or for a round too small to pay for them.
    pub fn compute(&mut self, store: &Store, start_station: usize, network: Network, candidates: &StationCandidates,
                   boardings_after: usize, arrivals: usize) {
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
            self.compute_trips(store, network);
            for station in network.first_station..network.end_station {
                self.feed_limit[station] = if station == start_station { NEVER } else { self.feeds[station] };
                self.arrival_limit[station] = self.threshold[station].max(self.feed_limit[station]);
            }
        }
    }

    /// Boarding at the event with this many minutes or more leads to no candidate.
    pub fn board_limit(&self, event: usize) -> i32 {
        if !self.active {
            return UNLIMITED;
        }
        match self.board_limit[event] {
            UNLIMITED_CHAR => UNLIMITED,
            limit => i32::from(limit),
        }
    }

    /// Arriving at the station with this many minutes or more boards nothing that leads to a candidate.
    pub fn feed_limit(&self, station: usize) -> i32 {
        if self.active { self.feed_limit[station] } else { UNLIMITED }
    }

    /// Backwards over each trip of the start's network: leaving an event, the ride arrives at the next stop after its
    /// leg, and goes on from there after its dwell if it may leave it.
    fn compute_trips(&mut self, store: &Store, network: Network) {
        self.feeds[network.first_station..network.end_station].fill(NEVER);
        for position in (network.first_trip..network.end_trip).rev() {
            let trip = store.network_trips()[position] as usize;
            let mut through = NEVER;
            for event in (store.first_event(trip)..store.end_event(trip)).rev() {
                let leg_minutes = store.board_leg_minutes(event);
                if leg_minutes == RIDE_ENDS {
                    self.board_limit[event] = 0;
                    through = NEVER;
                    continue;
                }
                let limit = self.arrival_limit[store.station(event + 1)].max(through);
                let board = limit - i32::from(leg_minutes);
                self.board_limit[event] = board.clamp(0, i32::from(UNLIMITED_CHAR)) as u16;
                through = limit - i32::from(store.through_minutes(event));
                let station = store.station(event);
                if board > self.feeds[station] {
                    self.feeds[station] = board;
                }
            }
        }
    }
}
