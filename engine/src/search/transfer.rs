//! The transfer part of a round: the arrivals of the previous round's rides, minus those a faster ride overtook,
//! grouped by station, and what each station's departures board from them. Only the arrivals boarded from get a label.

use std::mem::take;
use std::ops::Range;
use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering::Relaxed};

use super::arena::{LabelArena, NONE};
use super::limits::ProductiveLimits;
use super::parallel::Workers;
use super::progress::TripProgress;
use super::riding::Boarding;
use super::rides::RoundRides;
use super::window::{Arrivals, TransferWindow};
use super::TripDays;
use crate::days::Horizon;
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

/// What a part of the round's stations boards, by ascending station and each station's in departure order.
#[derive(Default)]
pub struct PartBoardings {
    // Until labelled, a boarding's previous label is an index into from_positions
    pub boardings: Vec<Boarding>,
    // The grouped positions of the arrivals boarded from, each once
    from_positions: Vec<usize>,
}

/// One station's arrivals sorted by arrival time, with each one's grouped position and trip.
#[derive(Default)]
struct StationArrivals {
    positions: Vec<usize>,
    trips: Vec<usize>,
    arrivals: Arrivals,
}

/// What one station's choice works with, kept from station to station.
struct StationScratch {
    arrivals: StationArrivals,
    // The arrivals' seconds << 32 | grouped position, to sort them by
    sort_keys: Vec<i64>,
    windows: Windows,
    // Per sorted arrival: its index into the part's from positions, while something boards from it
    from_index: Vec<Option<u32>>,
}

impl StationScratch {
    fn new(horizon: Horizon, parameters: &Parameters) -> StationScratch {
        let (min_wait, max_wait) = (parameters.min_wait_seconds, parameters.max_wait_seconds);
        StationScratch {
            arrivals: StationArrivals::default(),
            sort_keys: Vec::new(),
            windows: Windows {
                same_day: TransferWindow::new(SAME_DAY, horizon, min_wait, max_wait),
                overnight: TransferWindow::new(NEXT_DAY, horizon, min_wait, overnight_max_wait_seconds(max_wait)),
            },
            from_index: Vec::new(),
        }
    }
}

#[derive(Default)]
pub struct TransferRound {
    // Per station: the first position of its arrivals in grouped; one more entry for the end
    station_start: Vec<usize>,
    stations: Vec<usize>,
    // The round's arrivals, each station's together, in the order they came; what follows them is left from others
    grouped: Vec<AtomicU64>,
    // Per record of the rides: whether its arrival is left out, being overtaken or at the start station
    dropped: Vec<bool>,
    // Per part of the rides and station: how many of the part's arrivals it keeps, then where the next one goes
    part_next: Vec<Vec<u32>>,
    parts: Vec<PartBoardings>,
}

/// What a round reads besides its own state.
pub struct RoundContext<'a> {
    pub store: &'a Store,
    pub progress: &'a TripProgress,
    pub rides: &'a RoundRides,
    pub limits: &'a ProductiveLimits,
    pub trip_days: &'a TripDays<'a>,
    pub parameters: &'a Parameters,
    pub workers: Workers,
}

impl TransferRound {
    /// Has each station choose what it boards from the arrivals of the rides, for [`Self::parts`].
    pub fn choose_boardings(&mut self, context: &RoundContext, start_station: usize, network: Network) {
        self.group_by_station(context, start_station, network);
        let ranges = self.station_ranges(context.workers);
        let mut parts = take(&mut self.parts);
        parts.resize_with(ranges.len().max(parts.len()), PartBoardings::default);
        for part in &mut parts {
            part.boardings.clear();
            part.from_positions.clear();
        }
        // As many as threads work at once: a hub's queues are too large to keep some per part
        let idle = Mutex::new(Vec::new());
        context.workers.for_each(ranges.into_iter().zip(&mut parts), |(stations, part)| {
            let scratch = idle.lock().unwrap().pop();
            let mut scratch =
                scratch.unwrap_or_else(|| StationScratch::new(context.trip_days.horizon, context.parameters));
            for &station in &self.stations[stations] {
                self.board_at(context, station, &mut scratch, part);
            }
            idle.lock().unwrap().push(scratch);
        });
        self.parts = parts;
    }

    /// The round's boardings, in order through the parts.
    pub fn parts(&self) -> &[PartBoardings] {
        &self.parts
    }

    /// The stations in parts of about as many arrivals each, as a hub takes as long as many small stations.
    fn station_ranges(&self, workers: Workers) -> Vec<Range<usize>> {
        let arrivals = self.stations.last().map_or(0, |&last| self.station_start[last + 1]);
        let mut from = 0;
        workers
            .ranges(arrivals)
            .into_iter()
            .map(|part| {
                let to = self.stations.partition_point(|&station| self.station_start[station] < part.end);
                let stations = from..to;
                from = to;
                stations
            })
            .collect()
    }

    /// Marks, for the arena's next trim, the label each boarded-from arrival's ride boarded from, and its chain.
    pub fn keep_boarded_from(&self, rides: &RoundRides, arena: &mut LabelArena) {
        for &position in self.parts.iter().flat_map(|part| &part.from_positions) {
            let previous = rides.previous(ride_of(self.grouped_at(position)));
            if previous != NONE {
                arena.keep_with_earlier_rides(previous);
            }
        }
    }

    /// After the arena's trim: gives each arrival boarded from a label, the stations' in station order, and makes the
    /// boardings point to the labels.
    pub fn label_boarded_from(&mut self, store: &Store, rides: &RoundRides, labels: &mut LabelArena) {
        let total = self.parts.iter().map(|part| part.from_positions.len()).sum();
        let mut next_label = labels.reserve(total);
        for part in &mut self.parts {
            let first_label = next_label as i32;
            for &position in &part.from_positions {
                let arrival = self.grouped[position].load(Relaxed);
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
            for boarding in &mut part.boardings {
                boarding.previous += first_label;
            }
        }
    }

    /// Arrivals at the start station are left out: a round never offers them. A stable counting sort by station, in
    /// parts of the rides: each counts its arrivals per station, so it knows where in each station's run its own go.
    fn group_by_station(&mut self, context: &RoundContext, start_station: usize, network: Network) {
        let (store, rides, workers) = (context.store, context.rides, context.workers);
        self.dropped.clear();
        self.dropped.resize(rides.record_count(), false);
        let ranges = workers.ranges(rides.len());
        if self.part_next.len() < ranges.len() {
            self.part_next.resize(ranges.len(), Vec::new());
        }
        let part_next = &mut self.part_next[..ranges.len()];
        let mut parts = Vec::with_capacity(ranges.len());
        let mut dropped_after = self.dropped.as_mut_slice();
        for (range, counts) in ranges.iter().zip(part_next.iter_mut()) {
            let records = rides.record_start(range.end) - rides.record_start(range.start);
            let (dropped, after) = dropped_after.split_at_mut(records);
            dropped_after = after;
            parts.push((range.clone(), dropped, counts));
        }
        workers.for_each(parts, |(range, dropped, counts)| {
            counts.clear();
            counts.resize(store.station_count(), 0);
            count_kept(context, range, start_station, dropped, counts);
        });
        self.station_start.clear();
        self.station_start.resize(store.station_count() + 1, 0);
        self.stations.clear();
        let mut kept = 0;
        for station in network.first_station..network.end_station {
            self.station_start[station] = kept;
            for next in part_next.iter_mut() {
                let count = next[station];
                next[station] = kept as u32;
                kept += count as usize;
            }
            if kept > self.station_start[station] {
                self.stations.push(station);
            }
        }
        self.station_start[network.end_station] = kept;
        assert!(u32::try_from(kept).is_ok(), "Too many arrivals in a round: {kept}");
        if self.grouped.len() < kept {
            self.grouped.resize_with(kept, AtomicU64::default);
        }
        let (dropped, grouped) = (&self.dropped, &self.grouped);
        workers.for_each(ranges.into_iter().zip(part_next), |(range, next)| {
            for ride in range {
                let board_event = rides.board_event(ride);
                let mut minutes = 0;
                for (record, event) in (rides.record_start(ride)..rides.record_start(ride + 1)).zip(board_event + 1..) {
                    minutes += store.ride_leg_minutes(board_event, event - 1);
                    if dropped[record] {
                        continue;
                    }
                    let station = store.station(event);
                    // Each part has its own positions
                    grouped[next[station] as usize].store(arrival(ride, event - board_event, minutes), Relaxed);
                    next[station] += 1;
                }
            }
        });
    }

    fn grouped_at(&self, position: usize) -> u64 {
        self.grouped[position].load(Relaxed)
    }

    /// Adds what the station boards to its part's boardings.
    fn board_at(&self, context: &RoundContext, station: usize, scratch: &mut StationScratch,
                part: &mut PartBoardings) {
        let store = context.store;
        let parameters = context.parameters;
        let horizon = context.trip_days.horizon;
        let StationScratch { arrivals, sort_keys, windows, from_index } = scratch;
        self.sort_arrivals(context.rides, store, self.station_start[station]..self.station_start[station + 1],
                           sort_keys, arrivals);
        let count = arrivals.positions.len();
        windows.same_day.restart();
        windows.overnight.restart();
        from_index.clear();
        from_index.resize(count, None);
        let overnight_max_wait = overnight_max_wait_seconds(parameters.max_wait_seconds);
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
        let station_board = StationBoard { context, arrivals, shortest_minutes, catchable_days };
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
            station_board.board(position, departure_seconds, windows, from_index, part);
            position += 1;
        }
        while position < departures_end && store.departure_seconds_at(position) <= same_day_to {
            station_board.board(position, store.departure_seconds_at(position), windows, from_index, part);
            position += 1;
        }
    }

    /// Stable: equal times keep the order the arrivals came in, which is their grouped order.
    fn sort_arrivals(&self, rides: &RoundRides, store: &Store, grouped: Range<usize>, sort_keys: &mut Vec<i64>,
                     sorted: &mut StationArrivals) {
        sort_keys.clear();
        sort_keys.extend(grouped.map(|position| {
            i64::from(arrival_seconds(store, rides, self.grouped_at(position))) << 32 | position as i64
        }));
        sort_keys.sort_unstable();
        sorted.positions.clear();
        sorted.trips.clear();
        sorted.arrivals.arrival_seconds.clear();
        sorted.arrivals.start_seconds.clear();
        sorted.arrivals.days.clear();
        for &key in &*sort_keys {
            let position = (key & 0xffff_ffff) as usize;
            let seconds = (key >> 32) as i32;
            let arrival = self.grouped_at(position);
            sorted.positions.push(position);
            sorted.trips.push(store.trip_of(rides.board_event(ride_of(arrival))));
            sorted.arrivals.arrival_seconds.push(seconds);
            sorted.arrivals.start_seconds.push(seconds - duration_minutes(rides, arrival) * SECONDS_PER_MINUTE);
            sorted.arrivals.days.push(rides.days(ride_of(arrival)));
        }
    }
}

/// Marks which records of the rides are dropped, `dropped` holding only theirs, and counts the others per station.
fn count_kept(context: &RoundContext, range: Range<usize>, start_station: usize, dropped: &mut [bool],
              counts: &mut [u32]) {
    let (store, rides, progress) = (context.store, context.rides, context.progress);
    let first_record = rides.record_start(range.start);
    for ride in range {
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
                dropped[record - first_record] = true;
            } else {
                counts[station] += 1;
            }
        }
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
             from_index: &mut [Option<u32>], part: &mut PartBoardings) {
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
                let index = *from_index[from].get_or_insert_with(|| {
                    part.from_positions.push(self.arrivals.positions[from]);
                    (part.from_positions.len() - 1) as u32
                });
                part.boardings.push(Boarding::new(event, next_trip, extra_days, minutes, index as i32));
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
