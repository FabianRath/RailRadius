//! Rides one round's boardings (Java's `RoundRiding`) on one thread, in boarding order: records the trips' progress,
//! offers each station the round's candidates, and gives the next round a row per ride.
//!
//! A ride offers only the stops that can still become candidates of its round: faster than every ride with fewer
//! transfers, and at most [`MAX_SLOWER_MINUTES`] slower than the fastest offered there so far.

use super::arena::{LabelArena, NONE};
use super::candidates::{MAX_SLOWER_MINUTES, StationCandidates};
use super::progress::TripProgress;
use super::rides::RoundRides;
use super::transfer::StationBoardings;
use super::TripDays;
use crate::store::{Network, RIDE_ENDS, Store};

/// One boarding: its departure event, the days later than the arrival boarded from it leaves (0 or 1), the journey's
/// minutes at the departure and the label boarded from, [`NONE`] for a first ride.
struct Boarding {
    event: usize,
    extra_days: u32,
    minutes: i32,
    previous: i32,
}

/// What riding a boarding left: the stops it recorded and the stops it offers, as event and minutes.
struct Ridden {
    recorded_stops: usize,
    offers: Vec<(usize, i32)>,
}

/// What a round's rides need besides the boardings.
pub struct Round<'a> {
    pub start_station: usize,
    pub network: Network,
    pub transfers: usize,
    pub max_transfers: usize,
    pub trip_days: &'a TripDays<'a>,
}

#[derive(Default)]
pub struct RoundRiding {
    boardings: Vec<Boarding>,
    // Per station: the candidates' threshold at the round's start, and the fastest stop offered in the round so far
    fewer_minutes: Vec<i32>,
    offered_minutes: Vec<i32>,
}

/// What riding writes to.
pub struct RidingState<'a> {
    pub progress: &'a mut TripProgress,
    pub labels: &'a mut LabelArena,
    pub candidates: &'a mut StationCandidates,
    pub round_stations: &'a mut Vec<usize>,
    pub rides: &'a mut RoundRides,
}

impl RoundRiding {
    pub fn clear(&mut self) {
        self.boardings.clear();
    }

    pub fn add(&mut self, event: usize, extra_days: u32, minutes: i32, previous: i32) {
        self.boardings.push(Boarding { event, extra_days, minutes, previous });
    }

    /// The boardings the stations chose, by ascending station and each station's in departure order.
    pub fn add_all(&mut self, stations: Vec<StationBoardings>) {
        self.boardings.clear();
        for station in stations {
            for boarding in 0..station.len() {
                self.add(station.departure_event(boarding), station.extra_days(boarding),
                         station.board_minutes[boarding], station.from[boarding]);
            }
        }
    }

    /// Rides the boardings: records the trips' progress, offers each station the round's candidates in boarding
    /// order, and gives the next round a row per ride unless this is the last round.
    pub fn ride_all(&mut self, store: &Store, round: &Round, state: RidingState) {
        let station_count = store.station_count();
        self.fewer_minutes.resize(station_count, 0);
        self.offered_minutes.resize(station_count, 0);
        for station in round.network.first_station..round.network.end_station {
            self.fewer_minutes[station] = state.candidates.fastest_before(station);
            self.offered_minutes[station] = i32::MAX;
        }
        for boarding in &self.boardings {
            let trip = store.trip_of(boarding.event);
            if state.progress.claim(trip) {
                state.progress.place(trip, store.first_event(trip), store.end_event(trip));
            }
        }
        let ridden: Vec<Ridden> = (0..self.boardings.len())
            .map(|boarding| self.ride(store, round, state.progress, state.labels, boarding))
            .collect();
        state.rides.clear();
        for (boarding, ridden) in self.boardings.iter().zip(ridden) {
            let days = days(boarding, store, round.trip_days, state.labels);
            offer(boarding, &ridden, days, store, round, &mut *state.labels, &mut *state.candidates,
                  &mut *state.round_stations);
            // Nothing boards from the last round's arrivals
            if ridden.recorded_stops > 0 && round.transfers < round.max_transfers {
                state.rides.add(boarding.event, boarding.previous, boarding.minutes, days, ridden.recorded_stops);
            }
        }
    }

    /// Rides the boarding's trip on, recording each stop until an earlier ride was there no slower on all its days,
    /// or the trip leaves a stop at a time that runs on too few days.
    fn ride(&mut self, store: &Store, round: &Round, progress: &mut TripProgress, labels: &LabelArena,
            boarding: usize) -> Ridden {
        let boarding = &self.boardings[boarding];
        let board_at = boarding.event;
        let trip = store.trip_of(board_at);
        let end_event = store.end_event(trip);
        let slot_base = progress.slot(trip, 0);
        let days = days(boarding, store, round.trip_days, labels);
        let mut duration_minutes = boarding.minutes;
        let mut offers = Vec::new();
        let mut leg_minutes = store.board_leg_minutes(board_at);
        let mut event = board_at + 1;
        while event < end_event {
            if leg_minutes == RIDE_ENDS {
                break;
            }
            duration_minutes += i32::from(leg_minutes);
            leg_minutes = store.through_minutes(event);
            if progress.reached_no_slower(slot_base + event, duration_minutes, days) {
                break;
            }
            progress.record(slot_base + event, duration_minutes, days);
            let station = store.station(event);
            if station != round.start_station
                && duration_minutes < self.fewer_minutes[station]
                && duration_minutes - MAX_SLOWER_MINUTES <= self.offered_minutes[station]
            {
                self.offered_minutes[station] = self.offered_minutes[station].min(duration_minutes);
                offers.push((event, duration_minutes));
            }
            event += 1;
        }
        Ridden { recorded_stops: event - board_at - 1, offers }
    }
}

/// The boarding's offers to the stations' candidates, as riding it one after the others would.
#[allow(clippy::too_many_arguments)]
fn offer(boarding: &Boarding, ridden: &Ridden, days: u64, store: &Store, round: &Round, labels: &mut LabelArena,
         candidates: &mut StationCandidates, round_stations: &mut Vec<usize>) {
    if ridden.offers.is_empty() {
        return;
    }
    let trip = store.trip_of(boarding.event);
    let first_event = store.first_event(trip);
    let board_idx = boarding.event - first_event;
    for &(event, minutes) in &ridden.offers {
        let station = store.station(event);
        if candidates.enter(station, round.transfers as i32) {
            round_stations.push(station);
        }
        if !candidates.accepts(station, minutes) {
            continue;
        }
        let label = labels.add(trip, board_idx, event - first_event, minutes, boarding.previous, days);
        candidates.add(station, label, labels);
    }
}

/// The days the boarding rides on: those of its trip on which its arrival boarded from catches it.
fn days(boarding: &Boarding, store: &Store, trip_days: &TripDays, labels: &LabelArena) -> u64 {
    let days = trip_days.of(store.trip_of(boarding.event));
    if boarding.previous == NONE {
        return days;
    }
    days & trip_days.horizon.moved_forward(labels.horizon_days(boarding.previous), boarding.extra_days)
}
