//! A station's turn in a round: its departures are boarded from the last round's rides that arrive there.

use std::mem::replace;

use super::bounds::Bounds;
use super::common::PART_TRIPS;
use super::lists::{stop_of, trip_of};
use super::reach::{Catch, Limits, Wanted};
use super::rides::{Boarding, LastRides, Ride};
use super::state::{At, TripStates};
use super::timetable::Timetable;
use super::window::{Arrival, Waits, Window};
use crate::days::Horizon;
use crate::time::{SECONDS_PER_DAY, SECONDS_PER_MINUTE};

const MINUTES_PER_DAY: i32 = SECONDS_PER_DAY / SECONDS_PER_MINUTE;
// The window for waits past midnight; the other is for the same day
const OVERNIGHT: usize = 1;
// Arrivals' starts are compared as minute << 6 | the seconds of the arrival's time: of journeys with equal minutes the
// one with the later arrival first
const START_SECONDS_BITS: u32 = 6;

/// What a round only reads while it looks at stations, so that several threads can.
#[derive(Clone, Copy)]
pub struct Round<'a> {
    pub table: &'a Timetable,
    pub last: &'a LastRides,
    pub rides: &'a [Ride],
    pub min_wait: i32,
    // The most minutes a journey may take
    pub most_minutes: i32,
    // What this round's rides reached so far, if that is known: whoever brings nothing more need not board. Else such a
    // boarding is dropped when it is ridden
    pub reached: Option<&'a TripStates>,
}

/// The boardings of some stations in a row, in order.
#[derive(Default)]
pub struct Boardings {
    pub all: Vec<Boarding>,
    // Their places in all by the lane of their trip, and where each lane's start, one more for the end; on several
    // threads only
    by_lane: Vec<u32>,
    lane_start: Vec<u32>,
}

impl Boardings {
    pub fn clear(&mut self) {
        self.all.clear();
        self.by_lane.clear();
        self.lane_start.clear();
    }

    pub fn sort_lanes(&mut self, lanes: usize) {
        let lane = |boarding: &Boarding| trip_of(boarding.place) / PART_TRIPS % lanes;
        // A lane's start stands one place on until its boardings are put there
        self.lane_start.resize(lanes + 2, 0);
        for boarding in &self.all {
            self.lane_start[lane(boarding) + 2] += 1;
        }
        for lane in 1..self.lane_start.len() {
            self.lane_start[lane] += self.lane_start[lane - 1];
        }
        self.by_lane.resize(self.all.len(), 0);
        for (index, boarding) in self.all.iter().enumerate() {
            let next = &mut self.lane_start[lane(boarding) + 1];
            self.by_lane[*next as usize] = index as u32;
            *next += 1;
        }
    }

    pub fn of_lane(&self, lane: usize) -> impl Iterator<Item = (u32, &Boarding)> {
        let range = self.lane_start[lane] as usize..self.lane_start[lane + 1] as usize;
        self.by_lane[range].iter().map(|&index| (index, &self.all[index as usize]))
    }
}

/// A departure to board, on the days open at its next stop.
#[derive(Clone, Copy)]
struct Departure {
    position: u32,
    place: u32,
    open: u64,
    // Journeys that started before this minute of the departure's clock are too long
    earliest: i32,
}

/// One thread's room for a station's turn.
#[derive(Default)]
pub struct Boarder {
    window: [Window; 2],
    departures: Vec<(Departure, Option<At>)>,
    // The last round's rides that arrive, by time and in the order they were boarded, each with its start to compare
    arrivals: Vec<(i32, Arrival)>,
}

impl Boarder {
    pub fn start_search(&mut self, limits: &Limits, horizon: Horizon) {
        self.window[0].waits = Waits { max_seconds: limits.max_wait, overnight: None };
        self.window[OVERNIGHT].waits = Waits { max_seconds: limits.max_wait, overnight: Some(horizon) };
    }

    /// Boards the wanted departures from the wanted arrivals.
    pub fn board_wanted(&mut self, round: &Round, wanted: &Wanted, boardings: &mut Vec<Boarding>) {
        let table = round.table;
        let mut departures = std::mem::take(&mut self.departures);
        departures.clear();
        // What they reached is read for all at once: the reads are far apart
        departures.extend(wanted.catches.iter().map(|&Catch { position, days }| {
            let place = table.departures.place(position as usize);
            let at = round.reached.map(|states| states.at(trip_of(place), stop_of(place) + 1));
            (Departure { position, place, open: days, earliest: i32::MIN }, at)
        }));
        self.arrivals.clear();
        self.find_arrivals(round, wanted.arrivals.iter().map(|&position| position as usize), i32::MAX);
        if !self.arrivals.is_empty() {
            self.window.iter_mut().for_each(Window::restart);
            for &(departure, at) in &departures {
                self.board(round, departure, || at, boardings);
            }
        }
        self.departures = departures;
    }

    /// Boards what leaves the station and may still lead to a path within the journey limit.
    pub fn board_station(&mut self, round: &Round, station: usize, bounds: &Bounds, boardings: &mut Vec<Boarding>) {
        let table = round.table;
        let feed_minutes = bounds.feed_minutes(station);
        if feed_minutes < 0 {
            return;
        }
        self.arrivals.clear();
        self.find_arrivals(round, table.arrivals.range(station), feed_minutes);
        if self.arrivals.is_empty() {
            return;
        }
        self.window.iter_mut().for_each(Window::restart);
        for position in table.departures.range(station) {
            let place = table.departures.place(position);
            let most_minutes = bounds.board_minutes(table.sequence_stop(place));
            if most_minutes < 0 {
                continue;
            }
            let departure = Departure {
                position: position as u32,
                place,
                open: table.days(trip_of(place)),
                earliest: table.departures.minute(position) - most_minutes,
            };
            let at = || round.reached.map(|states| states.at(trip_of(place), stop_of(place) + 1));
            self.board(round, departure, at, boardings);
        }
    }

    /// Adds the last round's rides that arrive at the positions, by time and in the order they were boarded, of
    /// journeys of at most these minutes.
    fn find_arrivals(&mut self, round: &Round, positions: impl Iterator<Item = usize>, most_minutes: i32) {
        let list = &round.table.arrivals;
        let mut group = 0;
        for position in positions {
            let trip = trip_of(list.place(position));
            if !round.last.has(trip) {
                continue;
            }
            let seconds = list.seconds(position);
            if self.arrivals.get(group).is_some_and(|(_, first)| first.seconds != seconds) {
                group = self.arrivals.len();
            }
            let before = self.arrivals.len();
            self.add_arrivals(round, position, seconds, trip, most_minutes);
            if self.arrivals.len() > before && self.arrivals.len() > group + 1 {
                self.arrivals[group..].sort_unstable_by_key(|(_, arrival)| (arrival.ride, arrival.position));
            }
        }
    }

    /// Adds the trip's rides of the last round that arrive there: all but those on whose days later started ones
    /// arrive there too.
    fn add_arrivals(&mut self, round: &Round, position: usize, seconds: i32, trip: usize, most_minutes: i32) {
        let list = &round.table.arrivals;
        let stop = stop_of(list.place(position));
        let off = round.table.arrival_off_clock(position);
        let earliest = (list.minute(position) + off).saturating_sub(most_minutes);
        let (mut later_days, mut equal_days, mut start) = (0, 0, i16::MAX);
        for ride in round.last.of(trip) {
            if i32::from(ride.start) < earliest {
                break;
            }
            if !ride.calls_at(stop) {
                continue;
            }
            if ride.start < start {
                later_days |= equal_days;
                equal_days = 0;
                start = ride.start;
            }
            if ride.days & !later_days == 0 {
                continue;
            }
            equal_days |= ride.days;
            let start = (i32::from(ride.start) - off) << START_SECONDS_BITS | seconds % SECONDS_PER_MINUTE;
            let arrival = Arrival { ride: ride.number(), position: position as u32, days: ride.days, seconds };
            self.arrivals.push((start, arrival));
        }
    }

    /// Boards the departure from the arrivals that catch it: the latest starting one, then others for the days it
    /// leaves. Changing onto the train one arrives with is staying on it: if the window chose that, the departure is
    /// boarded from the other trains only.
    fn board(&mut self, round: &Round, departure: Departure, at: impl Fn() -> Option<At>,
             boardings: &mut Vec<Boarding>) {
        let before = boardings.len();
        if self.board_from_window(round, departure, &at, boardings) {
            return;
        }
        boardings.truncate(before);
        let table = round.table;
        let others = self.arrivals.iter().copied().filter(|(_, arrival)| {
            !table.same_train(trip_of(departure.place), trip_of(table.arrivals.place(arrival.position as usize)))
        });
        let others = others.collect();
        let windows = self.window.each_ref().map(Window::anew);
        let (all, all_windows) = (replace(&mut self.arrivals, others), replace(&mut self.window, windows));
        self.board_from_window(round, departure, &at, boardings);
        (self.arrivals, self.window) = (all, all_windows);
    }

    /// False if the window chose an arrival of the departure's own train.
    #[inline(always)]
    fn board_from_window(&mut self, round: &Round, departure: Departure, at: impl Fn() -> Option<At>,
                         boardings: &mut Vec<Boarding>) -> bool {
        let table = round.table;
        let position = departure.position as usize;
        let seconds = table.departures.seconds(position);
        for window in &mut self.window {
            window.move_to(&self.arrivals, seconds - round.min_wait, seconds);
        }
        // A start on the clock of the departure
        let start_of = |start: i32, window: usize| (start >> START_SECONDS_BITS) - window as i32 * MINUTES_PER_DAY;
        let [(same_day, mut same_day_choice), (overnight, mut overnight_choice)] =
            [0, OVERNIGHT].map(|window| self.window[window].choose());
        // i32::MIN where a window is empty
        let latest = same_day.max(overnight.saturating_sub(MINUTES_PER_DAY << START_SECONDS_BITS));
        if latest == i32::MIN || start_of(latest, 0) < departure.earliest {
            return true;
        }
        let off = table.departure_off_clock(position);
        // Whoever boards after the latest started no later, so the days this round has from there on are taken
        let at = at();
        let left = |days: u64, start: i32| match (round.reached, at) {
            (Some(states), Some(at)) => states.left(at, days, start),
            _ => days,
        };
        let mut wanted = left(departure.open, start_of(latest, 0) + off);
        let trip = trip_of(departure.place);
        let returns = table.returns(trip);
        while wanted != 0 {
            let same_day = self.window[0].best_for(&mut same_day_choice, wanted);
            let overnight = (overnight != i32::MIN)
                .then(|| self.window[OVERNIGHT].best_for(&mut overnight_choice, wanted)).flatten();
            let same_day = same_day.map(|(start, arrival)| (start_of(start, 0), *arrival));
            let overnight = overnight.map(|(start, arrival)| (start_of(start, OVERNIGHT), *arrival));
            // Overnight only if it starts later
            let best = match (same_day, overnight) {
                (Some(same_day), Some(overnight)) if overnight.0 > same_day.0 => Some(overnight),
                (same_day, overnight) => same_day.or(overnight),
            };
            let Some((start, arrival)) = best.filter(|&(start, _)| start >= departure.earliest) else { break };
            wanted = left(wanted, start + off);
            if arrival.days & wanted == 0 {
                continue;
            }
            wanted &= !arrival.days;
            if returns && table.same_train(trip, trip_of(table.arrivals.place(arrival.position as usize))) {
                return false;
            }
            boardings.push(Boarding {
                ride: Ride {
                    departure: departure.position,
                    previous: arrival.ride,
                    left_at: arrival.position,
                    start: i16::try_from(start + off).expect("a journey within three weeks"),
                },
                place: departure.place,
                days: arrival.days & departure.open,
            });
        }
        true
    }
}
