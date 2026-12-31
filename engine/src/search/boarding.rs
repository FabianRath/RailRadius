//! A station's turn in a round: its departures are boarded from the last round's rides that arrive there.

use std::mem::replace;

use super::bounds::Bounds;
use super::common::PART_TRIPS;
use super::lists::{stop_of, trip_of};
use super::pool::sort_into_lanes;
use super::reach::{Catch, Limits};
use super::rides::{Boarding, LastRides, Ride};
use super::starts::Starts;
use super::state::{At, TripStates};
use super::timetable::Timetable;
use super::window::{Arrival, START_SECONDS_BITS, Waits, Window, day_shifts, preferred};
use crate::days::DayMoves;
use crate::time::{SECONDS_PER_MINUTE, days_to_departure};

/// What a round only reads while it looks at stations, so that several threads can.
#[derive(Clone, Copy)]
pub struct Round<'a> {
    pub table: &'a Timetable,
    pub starts: &'a Starts,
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
    lane_start: Vec<usize>,
}

impl Boardings {
    pub fn clear(&mut self) {
        self.all.clear();
        self.by_lane.clear();
        self.lane_start.clear();
    }

    pub fn sort_lanes(&mut self, lanes: usize) {
        self.by_lane.resize(self.all.len(), 0);
        let lane_of = |index: usize| trip_of(self.all[index].place) / PART_TRIPS % lanes;
        sort_into_lanes(&mut self.lane_start, lanes, self.all.len(), lane_of,
                        |at, index| self.by_lane[at] = index as u32);
    }

    pub fn of_lane(&self, lane: usize) -> impl Iterator<Item = (u32, &Boarding)> {
        let range = self.lane_start[lane]..self.lane_start[lane + 1];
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
    // One per number of service days between the trains, per phase of the departures where the station has several and
    // per least wait of its departures, the station's first `used`
    windows: Vec<Window>,
    used: usize,
    // The search's waits, for each window to take with its number of days
    waits: Waits,
    departures: Vec<(Departure, Option<At>)>,
    // The last round's rides that arrive, by time and in the order they were boarded, each with its start to compare
    arrivals: Vec<(i32, Arrival)>,
}

impl Boarder {
    pub fn start_search(&mut self, limits: &Limits, day_moves: DayMoves) {
        self.waits = Waits { max_seconds: limits.max_wait, day_shift: 0, day_moves, phase: None, min_seconds: 0 };
    }

    /// Empties a window per number of service days with which a departure of the station, between these seconds, can be
    /// caught.
    fn open_windows(&mut self, round: &Round, station: usize, departures: (i32, i32)) {
        let arrivals = (self.arrivals[0].1.seconds, self.arrivals[self.arrivals.len() - 1].1.seconds);
        self.used = 0;
        let table = round.table;
        let min_wait = table.change_wait(station, round.min_wait);
        for day_shift in preferred(day_shifts(departures, arrivals, min_wait, self.waits.max_seconds)) {
            for phase in table.phases.of_departures(station, table.date_words) {
                for min_seconds in table.waits_at(station, round.min_wait) {
                    if self.used == self.windows.len() {
                        self.windows.push(Window::default());
                    }
                    let window = &mut self.windows[self.used];
                    window.restart();
                    window.waits = Waits { day_shift, phase, min_seconds, ..self.waits };
                    self.used += 1;
                }
            }
        }
    }

    /// Boards the wanted departures from the arrivals they wait for.
    pub fn board_wanted(&mut self, round: &Round, catches: &[Catch], awaited: &[u32], boardings: &mut Vec<Boarding>) {
        let table = round.table;
        let mut departures = std::mem::take(&mut self.departures);
        departures.clear();
        // What they reached is read for all at once: the reads are far apart
        departures.extend(catches.iter().map(|&Catch { position, days }| {
            let place = table.departures.place(position as usize);
            let at = round.reached.map(|states| states.at(trip_of(place), stop_of(place) + 1));
            (Departure { position, place, open: days, earliest: i32::MIN }, at)
        }));
        self.arrivals.clear();
        self.find_arrivals(round, awaited.iter().map(|&position| position as usize), i32::MAX);
        if !self.arrivals.is_empty() && !departures.is_empty() {
            let seconds = |of: &(Departure, Option<At>)| table.departures.seconds(of.0.position as usize);
            let station = table.station(departures[0].0.place);
            self.open_windows(round, station, (seconds(&departures[0]), seconds(&departures[departures.len() - 1])));
            for &(departure, at) in &departures {
                self.board(round, station, departure, || at, boardings);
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
        let range = table.departures.range(station);
        if self.arrivals.is_empty() || range.is_empty() {
            return;
        }
        let ends = (table.departures.seconds(range.start), table.departures.seconds(range.end - 1));
        self.open_windows(round, station, ends);
        for position in range {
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
            self.board(round, station, departure, at, boardings);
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
                self.sort_from(group);
                group = self.arrivals.len();
            }
            self.add_arrivals(round, position, seconds, trip, most_minutes);
        }
        self.sort_from(group);
    }

    /// Puts the arrivals of one second, from this one on, in the order their rides were boarded.
    fn sort_from(&mut self, first: usize) {
        self.arrivals[first..].sort_unstable_by_key(|(_, arrival)| (arrival.ride, arrival.position));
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
    fn board(&mut self, round: &Round, station: usize, departure: Departure, at: impl Fn() -> Option<At>,
             boardings: &mut Vec<Boarding>) {
        let before = boardings.len();
        if self.board_from_window(round, station, departure, &at, boardings) {
            return;
        }
        boardings.truncate(before);
        let table = round.table;
        let seconds = table.departures.seconds(departure.position as usize);
        let others = self.arrivals.iter().copied().filter(|(_, arrival)| {
            let other = trip_of(table.arrivals.place(arrival.position as usize));
            // Its run of another service day is another train
            !table.same_train(trip_of(departure.place), other) || days_to_departure(arrival.seconds, seconds) != 0
        });
        let others = others.collect();
        let windows = self.windows.iter().map(Window::anew).collect();
        let (all, all_windows) = (replace(&mut self.arrivals, others), replace(&mut self.windows, windows));
        self.board_from_window(round, station, departure, &at, boardings);
        (self.arrivals, self.windows) = (all, all_windows);
    }

    /// False if the window chose an arrival of the departure's own train.
    #[inline(always)]
    fn board_from_window(&mut self, round: &Round, station: usize, departure: Departure, at: impl Fn() -> Option<At>,
                         boardings: &mut Vec<Boarding>) -> bool {
        let table = round.table;
        let position = departure.position as usize;
        let seconds = table.departures.seconds(position);
        let trip = trip_of(departure.place);
        let phase = table.trip_phase[trip];
        let min_wait = table.wait_onto(station, departure.place, round.min_wait);
        let windows = &mut self.windows[..self.used];
        let mine = |window: &&mut Window| {
            window.waits.min_seconds == min_wait && window.waits.phase.is_none_or(|of| of == phase)
        };
        // The latest start of any window, on the clock of the departure; i32::MIN if all are empty
        let mut latest = i32::MIN;
        for window in windows.iter_mut().filter(mine) {
            let Waits { day_shift, phase, .. } = window.waits;
            window.move_to(&self.arrivals, seconds - min_wait, seconds, |arrival| {
                let arriving = trip_of(table.arrivals.place(arrival.position as usize));
                table.change_days(station, arriving, phase, day_shift)
            });
            let start = window.choose();
            if start != i32::MIN {
                latest = latest.max(window.minute_on_departures_clock(start));
            }
        }
        if latest == i32::MIN || latest < departure.earliest {
            return true;
        }
        let off = table.departure_off_clock(position);
        // Whoever boards after the latest started no later, so the days this round has from there on are taken
        let at = at();
        let left = |days: u64, start: i32| match (round.reached, at) {
            (Some(states), Some(at)) => states.left(at, days, start),
            _ => days,
        };
        let mut wanted = left(departure.open, latest + off);
        let returns = table.returns(trip);
        while wanted != 0 {
            // Of equal starts the first window's: a later one's only if it starts later
            let mut best: Option<(i32, Arrival)> = None;
            for window in windows.iter_mut().filter(mine) {
                if let Some((start, &arrival)) = window.best_for(wanted) {
                    let start = window.minute_on_departures_clock(start);
                    if best.is_none_or(|(known, _)| start > known) {
                        best = Some((start, arrival));
                    }
                }
            }
            let Some((start, arrival)) = best.filter(|&(start, _)| start >= departure.earliest) else { break };
            wanted = left(wanted, start + off);
            if arrival.days & wanted == 0 {
                continue;
            }
            wanted &= !arrival.days;
            let arrived = trip_of(table.arrivals.place(arrival.position as usize));
            if returns && table.same_train(trip, arrived) && days_to_departure(arrival.seconds, seconds) == 0 {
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
