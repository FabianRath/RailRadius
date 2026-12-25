//! Rides one round's boardings: records the trips' progress, offers each station the round's candidates, and gives the
//! next round a row per ride. A trip's rides depend on each other through its progress, so each trip belongs to one
//! part, which rides its boardings in boarding order; the parts are ridden at once. The candidates and rows then follow
//! on one thread in boarding order, as if the boardings were ridden one after the other.
//!
//! A ride offers only the stops that can still become candidates of its round: faster than every ride with fewer
//! transfers, and at most [`MAX_SLOWER_MINUTES`] slower than the fastest offered there so far. Which slower ones that
//! leaves out depends on the threads, so after the riding every offer slower than that goes, whatever the threads.

use std::sync::atomic::{AtomicI32, Ordering::Relaxed};

use super::arena::{LabelArena, NONE};
use super::candidates::StationCandidates;
use super::parallel::Workers;
use super::progress::TripProgress;
use super::rides::RoundRides;
use super::transfer::PartBoardings;
use super::TripDays;
use crate::fast::choice::MAX_SLOWER_MINUTES;
use crate::store::{Network, RIDE_ENDS, Store};

/// One boarding: its departure event and that one's trip, the days later than the arrival boarded from it leaves (0 or
/// 1), the journey's minutes at the departure and the label boarded from, [`NONE`] for a first ride.
#[derive(Clone, Copy, Default)]
pub struct Boarding {
    event: u32,
    trip: u32,
    extra_days: u32,
    minutes: i32,
    pub previous: i32,
}

impl Boarding {
    pub fn new(event: usize, trip: usize, extra_days: u32, minutes: i32, previous: i32) -> Boarding {
        Boarding { event: event as u32, trip: trip as u32, extra_days, minutes, previous }
    }

    fn event(&self) -> usize {
        self.event as usize
    }

    fn trip(&self) -> usize {
        self.trip as usize
    }
}

/// What riding a boarding left: the days it ran on, the stops it recorded and the end of its offers in its part's.
struct Ridden {
    days: u64,
    recorded_stops: usize,
    offers_end: usize,
}

/// The trips whose index leaves the part's remainder: their boardings in boarding order, each one's ride, and the stops
/// the rides offer as event and minutes.
#[derive(Default)]
struct Part {
    boardings: Vec<u32>,
    // The trips this search reaches first with them, their number of slots and where those start
    new_trips: Vec<usize>,
    slot_count: usize,
    first_slot: usize,
    ridden: Vec<Ridden>,
    offers: Vec<(usize, i32)>,
}

/// What a round's rides need besides the boardings.
pub struct Round<'a> {
    pub start_station: usize,
    pub network: Network,
    pub transfers: usize,
    pub max_transfers: usize,
    pub trip_days: &'a TripDays<'a>,
    pub workers: Workers,
}

#[derive(Default)]
pub struct RoundRiding {
    boardings: Vec<Boarding>,
    parts: Vec<Part>,
    // Per station: the candidates' threshold at the round's start, and the fastest stop offered in the round so far
    fewer_minutes: Vec<i32>,
    offered_minutes: Vec<AtomicI32>,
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
    /// Round 0's boardings: these departure events, which no ride comes before.
    pub fn start_with(&mut self, store: &Store, events: impl Iterator<Item = usize>) {
        self.boardings.clear();
        self.boardings.extend(events.map(|event| Boarding::new(event, store.trip_of(event), 0, 0, NONE)));
    }

    /// The boardings the stations chose, by ascending station and each station's in departure order.
    pub fn set_all(&mut self, parts: &[PartBoardings], workers: Workers) {
        self.boardings.resize(parts.iter().map(|part| part.boardings.len()).sum(), Boarding::default());
        let mut copies = Vec::with_capacity(parts.len());
        let mut after = self.boardings.as_mut_slice();
        for part in parts {
            let boardings;
            (boardings, after) = after.split_at_mut(part.boardings.len());
            copies.push((boardings, &part.boardings));
        }
        workers.for_each(copies, |(boardings, part)| boardings.copy_from_slice(part));
    }

    /// Rides the boardings: records the trips' progress, offers each station the round's candidates in boarding
    /// order, and gives the next round a row per ride unless this is the last round.
    pub fn ride_all(&mut self, store: &Store, round: &Round, state: RidingState) {
        let part_count = round.workers.parts();
        self.prepare(store, round, state.candidates, part_count);
        let boardings = &self.boardings;
        let progress = state.progress;
        let shared = &*progress;
        round.workers.for_each(&mut self.parts[..part_count], |part| part.claim_trips(store, boardings, shared));
        for part in &mut self.parts[..part_count] {
            part.first_slot = progress.allocate(part.slot_count);
        }
        let riding = Riding {
            store,
            round,
            boardings,
            progress,
            labels: state.labels,
            fewer_minutes: &self.fewer_minutes,
            offered_minutes: &self.offered_minutes,
        };
        round.workers.for_each(&mut self.parts[..part_count], |part| riding.ride_part(part));
        state.rides.clear();
        let mut next = vec![0; part_count];
        for boarding in boardings {
            let part_index = boarding.trip() % part_count;
            let part = &self.parts[part_index];
            let i = next[part_index];
            next[part_index] += 1;
            let ridden = &part.ridden[i];
            let offers_start = if i == 0 { 0 } else { part.ridden[i - 1].offers_end };
            let offers = part.offers[offers_start..ridden.offers_end].iter().copied().filter(|&(event, minutes)| {
                minutes - MAX_SLOWER_MINUTES <= self.offered_minutes[store.station(event)].load(Relaxed)
            });
            offer(boarding, offers, ridden.days, store, round, &mut *state.labels,
                  &mut *state.candidates, &mut *state.round_stations);
            // Nothing boards from the last round's arrivals
            if ridden.recorded_stops > 0 && round.transfers < round.max_transfers {
                state.rides.add(boarding.event(), boarding.previous, boarding.minutes, ridden.days,
                                ridden.recorded_stops);
            }
        }
    }

    fn prepare(&mut self, store: &Store, round: &Round, candidates: &StationCandidates, part_count: usize) {
        self.fewer_minutes.resize(store.station_count(), 0);
        self.offered_minutes.resize_with(store.station_count(), AtomicI32::default);
        for station in round.network.first_station..round.network.end_station {
            self.fewer_minutes[station] = candidates.fastest_before(station);
            *self.offered_minutes[station].get_mut() = i32::MAX;
        }
        if self.parts.len() < part_count {
            self.parts.resize_with(part_count, Part::default);
        }
        for part in &mut self.parts {
            part.boardings.clear();
        }
        for (i, boarding) in self.boardings.iter().enumerate() {
            self.parts[boarding.trip() % part_count].boardings.push(i as u32);
        }
    }
}

impl Part {
    /// Claims the trips the part's boardings reach first in this search, and counts their slots.
    fn claim_trips(&mut self, store: &Store, boardings: &[Boarding], progress: &TripProgress) {
        self.new_trips.clear();
        self.slot_count = 0;
        for &boarding in &self.boardings {
            let trip = boardings[boarding as usize].trip();
            if progress.claim(trip) {
                self.new_trips.push(trip);
                self.slot_count += store.end_event(trip) - store.first_event(trip);
            }
        }
    }
}

/// What the parts share while they are ridden.
struct Riding<'a> {
    store: &'a Store,
    round: &'a Round<'a>,
    boardings: &'a [Boarding],
    progress: &'a TripProgress,
    labels: &'a LabelArena,
    fewer_minutes: &'a [i32],
    offered_minutes: &'a [AtomicI32],
}

impl Riding<'_> {
    fn ride_part(&self, part: &mut Part) {
        let mut slot = part.first_slot;
        for &trip in &part.new_trips {
            let first_event = self.store.first_event(trip);
            self.progress.place(trip, first_event, slot);
            slot += self.store.end_event(trip) - first_event;
        }
        part.ridden.clear();
        part.offers.clear();
        for &boarding in &part.boardings {
            let ridden = self.ride(&self.boardings[boarding as usize], &mut part.offers);
            part.ridden.push(ridden);
        }
    }

    /// Rides the boarding's trip on, recording each stop until an earlier ride was there no slower on all its days,
    /// or the trip leaves a stop at a time that runs on too few days. A stop where passengers may not leave is recorded
    /// but not offered.
    fn ride(&self, boarding: &Boarding, offers: &mut Vec<(usize, i32)>) -> Ridden {
        let (store, progress) = (self.store, self.progress);
        let end_event = store.end_event(boarding.trip());
        let mut slot = progress.slot(boarding.trip(), boarding.event());
        let days = self.days(boarding);
        let mut duration_minutes = boarding.minutes;
        let mut leg_minutes = store.board_leg_minutes(boarding.event());
        let mut event = boarding.event() + 1;
        while event < end_event {
            if leg_minutes == RIDE_ENDS {
                break;
            }
            duration_minutes += i32::from(leg_minutes);
            leg_minutes = store.through_minutes(event);
            slot += 1;
            if progress.reached_no_slower(slot, duration_minutes, days) {
                break;
            }
            progress.record(slot, duration_minutes, days);
            let station = store.station(event);
            if station != self.round.start_station && duration_minutes < self.fewer_minutes[station]
                && store.may_alight(event)
            {
                let offered_minutes = self.offered_minutes[station].load(Relaxed);
                if duration_minutes - MAX_SLOWER_MINUTES <= offered_minutes {
                    if duration_minutes < offered_minutes {
                        self.offered_minutes[station].fetch_min(duration_minutes, Relaxed);
                    }
                    offers.push((event, duration_minutes));
                }
            }
            event += 1;
        }
        Ridden { days, recorded_stops: event - boarding.event() - 1, offers_end: offers.len() }
    }

    /// The days the boarding rides on: those of its trip on which its arrival boarded from catches it.
    fn days(&self, boarding: &Boarding) -> u64 {
        let trip_days = self.round.trip_days;
        let days = trip_days.of(boarding.trip());
        if boarding.previous == NONE {
            return days;
        }
        days & trip_days.horizon.moved_forward(self.labels.horizon_days(boarding.previous), boarding.extra_days)
    }
}

/// The boarding's offers to the stations' candidates, as riding it one after the others would.
#[allow(clippy::too_many_arguments)]
fn offer(boarding: &Boarding, offers: impl Iterator<Item = (usize, i32)>, days: u64, store: &Store,
         round: &Round, labels: &mut LabelArena, candidates: &mut StationCandidates, round_stations: &mut Vec<usize>) {
    let trip = boarding.trip();
    let first_event = store.first_event(trip);
    let board_idx = boarding.event() - first_event;
    for (event, minutes) in offers {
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
