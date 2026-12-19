//! The transfer part of a round (Java's `CompactTransferRound`): the arrivals of the previous round's rides, minus
//! those a faster ride overtook, grouped by station, and what each station's departures board from them. Only the
//! arrivals boarded from get a label.

use super::arena::{LabelArena, NONE};
use super::limits::ProductiveLimits;
use super::progress::TripProgress;
use super::rides::RoundRides;
use super::window::{Arrivals, TransferWindow};
use super::TripDays;
use crate::store::{Network, RIDE_ENDS, Store};
use crate::time::{MAX_OVERNIGHT_GAP_SECONDS, SECONDS_PER_DAY, SECONDS_PER_MINUTE, diff_minutes};

const SAME_DAY: u32 = 0;
const NEXT_DAY: u32 = 1;
// A grouped arrival is its ride << RIDE_SHIFT | its stops after the board event << MINUTES_BITS | the minutes
// since boarding
const MINUTES_BITS: u32 = 18;
const STOPS_BITS: u32 = 15;
const RIDE_SHIFT: u32 = MINUTES_BITS + STOPS_BITS;

/// The days a search boards its trips on and its wait window.
pub struct Parameters {
    pub min_wait_seconds: i32,
    pub max_wait_seconds: i32,
}

/// The longest wait past midnight a search allows: its max wait, at most the longest that [`diff_minutes`] counts as
/// crossing midnight.
fn overnight_max_wait_seconds(max_wait_seconds: i32) -> i32 {
    max_wait_seconds.min(MAX_OVERNIGHT_GAP_SECONDS)
}

/// What one station boards, in departure order.
#[derive(Default)]
pub struct StationBoardings {
    // departure event << 1 | extra days (0 or 1)
    departures: Vec<usize>,
    // The arrival boarded from as an index into from_positions, until labelled: then the arrival's label
    pub from: Vec<i32>,
    pub board_minutes: Vec<i32>,
    // The grouped positions of the arrivals boarded from, each once
    from_positions: Vec<usize>,
}

impl StationBoardings {
    pub fn len(&self) -> usize {
        self.departures.len()
    }

    pub fn departure_event(&self, boarding: usize) -> usize {
        self.departures[boarding] >> 1
    }

    /// How many days later than the arrival boarded from the departure leaves: 0, or 1 past midnight.
    pub fn extra_days(&self, boarding: usize) -> u32 {
        (self.departures[boarding] & 1) as u32
    }

    fn add(&mut self, departure_event: usize, extra_days: u32, from_index: usize, minutes: i32) {
        self.departures.push(departure_event << 1 | extra_days as usize);
        self.from.push(from_index as i32);
        self.board_minutes.push(minutes);
    }

    fn add_from(&mut self, position: usize) -> usize {
        self.from_positions.push(position);
        self.from_positions.len() - 1
    }
}

/// One station's arrivals sorted by arrival time, with each one's grouped position and trip.
struct StationArrivals {
    positions: Vec<usize>,
    trips: Vec<usize>,
    arrivals: Arrivals,
}

#[derive(Default)]
pub struct TransferRound {
    // Per station: the first position of its arrivals in grouped; one more entry for the end
    station_start: Vec<usize>,
    stations: Vec<usize>,
    // The round's arrivals, each station's together, in the order they came
    grouped: Vec<u64>,
    // Per record of the rides: whether its arrival is left out, being overtaken or at the start station
    dropped: Vec<bool>,
}

/// What a round reads besides its own state.
pub struct RoundContext<'a> {
    pub store: &'a Store,
    pub progress: &'a TripProgress,
    pub rides: &'a RoundRides,
    pub limits: &'a ProductiveLimits,
    pub trip_days: &'a TripDays<'a>,
    pub parameters: &'a Parameters,
}

impl TransferRound {
    /// What each station boards from the arrivals of the rides, by ascending station index.
    pub fn boardings(&mut self, context: &RoundContext, start_station: usize, network: Network)
                     -> Vec<StationBoardings> {
        self.group_by_station(context, start_station, network);
        let stations = std::mem::take(&mut self.stations);
        let boardings = stations.iter().map(|&station| self.boardings_at(context, station)).collect();
        self.stations = stations;
        boardings
    }

    /// Marks, for the arena's next trim, the label each boarded-from arrival's ride boarded from, and its chain.
    pub fn keep_boarded_from(&self, boarded: &[StationBoardings], rides: &RoundRides, arena: &mut LabelArena) {
        for station in boarded {
            for &position in &station.from_positions {
                let previous = rides.previous(ride_of(self.grouped[position]));
                if previous != NONE {
                    arena.keep_with_earlier_rides(previous);
                }
            }
        }
    }

    /// After the arena's trim: gives each arrival boarded from a label, the stations' in station order, and makes the
    /// boardings point to the labels.
    pub fn label_boarded_from(&self, boarded: &mut [StationBoardings], store: &Store, rides: &RoundRides,
                              labels: &mut LabelArena) {
        let total = boarded.iter().map(|station| station.from_positions.len()).sum();
        let mut next_label = labels.reserve(total);
        for station in boarded {
            let first_label = next_label;
            for &position in &station.from_positions {
                let arrival = self.grouped[position];
                let ride = ride_of(arrival);
                let board_event = rides.board_event(ride);
                let trip = store.trip_of(board_event);
                let board_idx = board_event - store.first_event(trip);
                let previous = rides.previous(ride);
                let previous = if previous == NONE { NONE } else { labels.trimmed_index(previous) };
                labels.set(next_label, trip, board_idx, board_idx + stops_of(arrival), duration_minutes(rides, arrival),
                           previous, rides.days(ride));
                next_label += 1;
            }
            for from in &mut station.from {
                *from += first_label as i32;
            }
        }
    }

    /// Arrivals at the start station are left out: a round never offers them. A stable counting sort by station.
    fn group_by_station(&mut self, context: &RoundContext, start_station: usize, network: Network) {
        let (store, rides) = (context.store, context.rides);
        self.dropped.clear();
        self.dropped.resize(rides.record_count(), false);
        for ride in 0..rides.len() {
            self.mark_dropped(context, ride, start_station);
        }
        self.station_start.clear();
        self.station_start.resize(store.station_count() + 1, 0);
        for ride in 0..rides.len() {
            let board_event = rides.board_event(ride);
            for (record, event) in (rides.record_start(ride)..rides.record_start(ride + 1)).zip(board_event + 1..) {
                if !self.dropped[record] {
                    self.station_start[store.station(event) + 1] += 1;
                }
            }
        }
        for station in network.first_station..network.end_station {
            self.station_start[station + 1] += self.station_start[station];
        }
        let kept = self.station_start[network.end_station];
        self.grouped.clear();
        self.grouped.resize(kept, 0);
        let mut next = self.station_start.clone();
        for ride in 0..rides.len() {
            let board_event = rides.board_event(ride);
            let mut minutes = 0;
            for (record, event) in (rides.record_start(ride)..rides.record_start(ride + 1)).zip(board_event + 1..) {
                minutes += store.ride_leg_minutes(board_event, event - 1);
                if self.dropped[record] {
                    continue;
                }
                let station = store.station(event);
                self.grouped[next[station]] = arrival(ride, event - board_event, minutes);
                next[station] += 1;
            }
        }
        self.stations.clear();
        for station in network.first_station..network.end_station {
            if self.station_start[station + 1] > self.station_start[station] {
                self.stations.push(station);
            }
        }
    }

    fn mark_dropped(&mut self, context: &RoundContext, ride: usize, start_station: usize) {
        let (store, rides, progress) = (context.store, context.rides, context.progress);
        let board_event = rides.board_event(ride);
        let trip = store.trip_of(board_event);
        let days = rides.days(ride);
        let mut minutes = rides.board_minutes(ride);
        for (record, event) in (rides.record_start(ride)..rides.record_start(ride + 1)).zip(board_event + 1..) {
            minutes += store.ride_leg_minutes(board_event, event - 1);
            let station = store.station(event);
            if station == start_station
                || minutes >= context.limits.feed_limit(station)
                || progress.reached_faster(progress.slot(trip, event), minutes, days)
            {
                self.dropped[record] = true;
            }
        }
    }

    fn boardings_at(&self, context: &RoundContext, station: usize) -> StationBoardings {
        let store = context.store;
        let parameters = context.parameters;
        let horizon = context.trip_days.horizon;
        let arrivals = self.sorted_arrivals(context.rides, store, self.station_start[station],
                                            self.station_start[station + 1]);
        let count = arrivals.positions.len();
        let overnight_max_wait = overnight_max_wait_seconds(parameters.max_wait_seconds);
        let mut windows = Windows {
            same_day: TransferWindow::new(count, SAME_DAY, horizon, parameters.min_wait_seconds,
                                          parameters.max_wait_seconds),
            overnight: TransferWindow::new(count, NEXT_DAY, horizon, parameters.min_wait_seconds, overnight_max_wait),
        };
        let mut boardings = StationBoardings::default();
        // Per sorted arrival: its index into the boardings' from positions, while something boards from it
        let mut from_index: Vec<Option<usize>> = vec![None; count];
        let arrival_seconds = &arrivals.arrivals.arrival_seconds;
        let (first_arrival, last_arrival) = (arrival_seconds[0], arrival_seconds[count - 1]);
        let overnight_from = first_arrival + parameters.min_wait_seconds - SECONDS_PER_DAY;
        let mut overnight_to = last_arrival + overnight_max_wait - SECONDS_PER_DAY;
        let same_day_from = first_arrival + parameters.min_wait_seconds;
        let same_day_to = last_arrival + parameters.max_wait_seconds;
        let mut shortest_minutes = i32::MAX;
        let mut arrival_days = 0;
        for i in 0..count {
            shortest_minutes = shortest_minutes
                .min((arrival_seconds[i] - arrivals.arrivals.start_seconds[i]) / SECONDS_PER_MINUTE);
            arrival_days |= arrivals.arrivals.days[i];
        }
        // The days any boarding here can ride on, the same day or after midnight
        let catchable_days = arrival_days | horizon.moved_forward(arrival_days, NEXT_DAY);
        let station_board = StationBoard { context, arrivals: &arrivals, shortest_minutes, catchable_days };
        let departures_end = store.departures_end(station);
        let mut position = store.first_departure_at(station, overnight_from);
        while position < departures_end {
            let departure_seconds = store.departure_seconds_at(position);
            if departure_seconds > overnight_to {
                if departure_seconds >= same_day_from {
                    break;
                }
                position = position.max(store.first_departure_at(station, same_day_from));
                overnight_to = i32::MIN;
                continue;
            }
            station_board.board(position, departure_seconds, &mut windows, &mut from_index, &mut boardings);
            position += 1;
        }
        while position < departures_end && store.departure_seconds_at(position) <= same_day_to {
            station_board.board(position, store.departure_seconds_at(position), &mut windows, &mut from_index,
                                &mut boardings);
            position += 1;
        }
        boardings
    }

    /// Stable: equal times keep the order the arrivals came in, which is their grouped order.
    fn sorted_arrivals(&self, rides: &RoundRides, store: &Store, from: usize, to: usize) -> StationArrivals {
        let mut keys: Vec<i64> = (from..to)
            .map(|position| i64::from(arrival_seconds(store, rides, self.grouped[position])) << 32 | position as i64)
            .collect();
        keys.sort_unstable();
        let mut sorted = StationArrivals {
            positions: Vec::with_capacity(keys.len()),
            trips: Vec::with_capacity(keys.len()),
            arrivals: Arrivals {
                arrival_seconds: Vec::with_capacity(keys.len()),
                start_seconds: Vec::with_capacity(keys.len()),
                days: Vec::with_capacity(keys.len()),
            },
        };
        for key in keys {
            let position = (key & 0xffff_ffff) as usize;
            let seconds = (key >> 32) as i32;
            let arrival = self.grouped[position];
            sorted.positions.push(position);
            sorted.trips.push(store.trip_of(rides.board_event(ride_of(arrival))));
            sorted.arrivals.arrival_seconds.push(seconds);
            sorted.arrivals.start_seconds.push(seconds - duration_minutes(rides, arrival) * SECONDS_PER_MINUTE);
            sorted.arrivals.days.push(rides.days(ride_of(arrival)));
        }
        sorted
    }
}

/// The same-day window and the one for waits past midnight, over one station's arrivals.
struct Windows {
    same_day: TransferWindow,
    overnight: TransferWindow,
}

/// What boarding at one station reads.
struct StationBoard<'a> {
    context: &'a RoundContext<'a>,
    arrivals: &'a StationArrivals,
    shortest_minutes: i32,
    catchable_days: u64,
}

impl StationBoard<'_> {
    /// Boards the departure from the arrival that catches it with the shortest journey so far, then from slower ones
    /// only for days of the departing trip that no faster one runs on (B33).
    fn board(&self, position: usize, departure_seconds: i32, windows: &mut Windows,
             from_index: &mut [Option<usize>], boardings: &mut StationBoardings) {
        let context = self.context;
        let store = context.store;
        let arrivals = &self.arrivals.arrivals;
        let event = store.departure_event_at(position);
        let leg_minutes = store.board_leg_minutes(event);
        if leg_minutes == RIDE_ENDS {
            return;
        }
        let leg_minutes = i32::from(leg_minutes);
        let limit = context.limits.board_limit(event);
        // No arrival boards with fewer minutes than its journey took so far
        if limit <= self.shortest_minutes {
            return;
        }
        let next_trip = store.trip_of(event);
        let next_days = context.trip_days.of(next_trip);
        let catchable = next_days & self.catchable_days;
        if catchable == 0 {
            return;
        }
        // What earlier rounds left at the trip's next stop: riding only lowers it, so it holds while stations choose
        let mut reached_minutes = i32::MAX;
        let mut reached_days = 0;
        let progress = context.progress;
        if progress.reached(next_trip) {
            let slot = progress.slot(next_trip, event + 1);
            reached_minutes = progress.duration_at(slot);
            reached_days = progress.reached_days_at(slot);
        }
        let horizon = context.trip_days.horizon;
        let mut served = 0u64;
        while next_days & !served != 0 {
            let same_day_head = windows.same_day.head_for(arrivals, departure_seconds);
            let overnight_head = windows.overnight.head_for(arrivals, departure_seconds);
            if same_day_head.is_none() && overnight_head.is_none() {
                return;
            }
            // The heads board with the fewest minutes any arrival can: if that can't ride on, nothing can
            let fewest_minutes = self.minutes_or_max(same_day_head, departure_seconds)
                .min(self.minutes_or_max(overnight_head, departure_seconds));
            if fewest_minutes >= limit
                || (reached_minutes as i64 <= fewest_minutes as i64 + leg_minutes as i64
                    && catchable & !reached_days == 0)
            {
                return;
            }
            let same_day_from = windows.same_day.best_for(arrivals, departure_seconds, next_days, served);
            let overnight_from = windows.overnight.best_for(arrivals, departure_seconds, next_days, served);
            let same_day_minutes = self.minutes_or_max(same_day_from, departure_seconds);
            let overnight_minutes = self.minutes_or_max(overnight_from, departure_seconds);
            if same_day_from.is_none() && overnight_from.is_none() {
                return;
            }
            // Overnight wins only when it is strictly shorter
            let overnight_wins = overnight_minutes < same_day_minutes;
            let (from, extra_days, minutes) = if overnight_wins {
                (overnight_from.expect("overnight wins only with an arrival"), NEXT_DAY, overnight_minutes)
            } else {
                (same_day_from.expect("same day wins only with an arrival"), SAME_DAY, same_day_minutes)
            };
            let ride_days = next_days & horizon.moved_forward(arrivals.days[from], extra_days);
            served |= ride_days;
            // Later arrivals board with no fewer minutes
            if minutes >= limit {
                return;
            }
            // Staying on this trip beats changing onto it from any arrival. A ride that can't record the trip's next
            // stop records nothing, so it is not boarded
            let rides_on = reached_minutes as i64 > minutes as i64 + leg_minutes as i64 || ride_days & !reached_days != 0;
            if self.arrivals.trips[from] != next_trip && rides_on {
                let index = *from_index[from].get_or_insert_with(|| boardings.add_from(self.arrivals.positions[from]));
                boardings.add(event, extra_days, index, minutes);
            }
        }
    }

    /// Journey time up to the departure, the wait included; `i32::MAX` for no arrival.
    fn minutes_or_max(&self, position: Option<usize>, departure_seconds: i32) -> i32 {
        let Some(position) = position else { return i32::MAX };
        let arrivals = &self.arrivals.arrivals;
        let arrival_seconds = arrivals.arrival_seconds[position];
        (arrival_seconds - arrivals.start_seconds[position]) / SECONDS_PER_MINUTE
            + diff_minutes(arrival_seconds, departure_seconds)
    }
}

fn arrival(ride: usize, stops: usize, minutes: i32) -> u64 {
    assert!(stops < 1 << STOPS_BITS && minutes < 1 << MINUTES_BITS,
            "Ride {ride} is too long to group: {stops} stops, {minutes} minutes");
    (ride as u64) << RIDE_SHIFT | (stops as u64) << MINUTES_BITS | minutes as u64
}

fn ride_of(arrival: u64) -> usize {
    (arrival >> RIDE_SHIFT) as usize
}

fn stops_of(arrival: u64) -> usize {
    ((arrival >> MINUTES_BITS) & ((1 << STOPS_BITS) - 1)) as usize
}

fn duration_minutes(rides: &RoundRides, arrival: u64) -> i32 {
    rides.board_minutes(ride_of(arrival)) + (arrival & ((1 << MINUTES_BITS) - 1)) as i32
}

fn arrival_seconds(store: &Store, rides: &RoundRides, arrival: u64) -> i32 {
    store.arrival_seconds(rides.board_event(ride_of(arrival)) + stops_of(arrival))
}
