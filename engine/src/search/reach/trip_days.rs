//! The first pass's trips: from which stop on which days are settled, and which this round reached. Both only grow
//! along a trip, so each is a few steps: the stop a step begins at and the days up to there. A trip's state is one cache
//! line; those that need more steps get days per stop.

use super::{PART_TRIPS, Piece};
use crate::search::common::{SETTLED_STEPS, UNUSED, last_step, make_room};
use crate::search::timetable::Timetable;

const ROUND_STEPS: usize = 2;

#[derive(Clone, Copy)]
#[repr(C, align(64))]
struct Days {
    // The days the trip runs on
    runs: u64,
    settled_days: [u64; SETTLED_STEPS],
    round_days: [u64; ROUND_STEPS],
    settled_stop: [u8; SETTLED_STEPS],
    round_stop: [u8; ROUND_STEPS],
    stop_count: u8,
    // Which search it is of; another one's is empty
    search: u8,
    // Whether its stops have days each, from settled_days[0] on
    per_stop: bool,
}

#[derive(Clone, Copy)]
struct StopDays {
    settled: u64,
    round: u64,
}

pub struct TripDays {
    trips: Vec<Days>,
    search: u8,
    // Per part of the trips the days per stop of its own
    stops: Vec<Vec<StopDays>>,
}

/// One part's trips, for the thread that changes them.
pub struct DaysPart<'a> {
    first_trip: usize,
    trips: &'a mut [Days],
    search: u8,
    stops: &'a mut Vec<StopDays>,
}

impl Days {
    fn settled_at(&self, stop: usize) -> u64 {
        last_step(&self.settled_stop, &self.settled_days, stop)
    }

    fn round_at(&self, stop: usize) -> u64 {
        last_step(&self.round_stop, &self.round_days, stop)
    }

    /// Adds days from the stop on to the round's; false if that takes more steps than there are.
    fn add(&mut self, stop: usize, days: u64) -> bool {
        let mut steps = [(UNUSED, 0u64); ROUND_STEPS + 1];
        let (mut kept, mut before, mut last, mut i) = (0, 0, 0, 0);
        let mut push = |begins: u8, days: u64| {
            if days != last {
                steps[kept] = (begins, days);
                last = days;
                kept += 1;
            }
        };
        while i < ROUND_STEPS && usize::from(self.round_stop[i]) <= stop {
            before = self.round_days[i];
            if usize::from(self.round_stop[i]) < stop {
                push(self.round_stop[i], before);
            }
            i += 1;
        }
        push(stop as u8, before | days);
        while i < ROUND_STEPS && self.round_stop[i] != UNUSED {
            push(self.round_stop[i], self.round_days[i] | days);
            i += 1;
        }
        if kept > ROUND_STEPS {
            return false;
        }
        for (i, &(begins, days)) in steps[..ROUND_STEPS].iter().enumerate() {
            (self.round_stop[i], self.round_days[i]) = (begins, days);
        }
        true
    }

    /// Settles the round's days and adds where they are new; false, with nothing changed, if there are too many steps.
    fn settle(&mut self, pieces: &mut Vec<Piece>) -> bool {
        let first = pieces.len();
        let mut steps = [(UNUSED, 0u64); SETTLED_STEPS];
        let (mut i, mut j, mut count) = (0, 0, 0);
        let (mut settled, mut round, mut last) = (0, 0, 0);
        loop {
            let a = self.settled_stop.get(i).copied().unwrap_or(UNUSED);
            let b = self.round_stop.get(j).copied().unwrap_or(UNUSED);
            let begins = a.min(b);
            if begins == UNUSED {
                break;
            }
            if a == begins {
                settled = self.settled_days[i];
                i += 1;
            }
            if b == begins {
                round = self.round_days[j];
                j += 1;
            }
            add_piece(pieces, first, round & !settled, begins);
            if settled | round != last {
                last = settled | round;
                if count == SETTLED_STEPS {
                    pieces.truncate(first);
                    return false;
                }
                steps[count] = (begins, last);
                count += 1;
            }
        }
        end_pieces(pieces, first, self.stop_count);
        for (i, &(begins, days)) in steps.iter().enumerate() {
            (self.settled_stop[i], self.settled_days[i]) = (begins, days);
        }
        self.round_stop = [UNUSED; ROUND_STEPS];
        true
    }
}

fn add_piece(pieces: &mut Vec<Piece>, first: usize, days: u64, from: u8) {
    if pieces.len() > first {
        let last = pieces.last_mut().expect("a piece");
        if last.days == days && last.to == UNUSED {
            return;
        }
        last.to = last.to.min(from);
    }
    if days != 0 {
        make_room(pieces);
        pieces.push(Piece { days, from, to: UNUSED, last_of_trip: false });
    }
}

fn end_pieces(pieces: &mut [Piece], first: usize, stop_count: u8) {
    if pieces.len() > first {
        let last = pieces.last_mut().expect("a piece");
        last.to = last.to.min(stop_count);
        last.last_of_trip = true;
    }
}

impl TripDays {
    pub fn new(table: &Timetable) -> TripDays {
        let stops = (0..table.ridden_trips.div_ceil(PART_TRIPS)).map(|_| Vec::new()).collect();
        TripDays { trips: Vec::new(), search: 0, stops }
    }

    /// Frees the trips and their days per stop; the next search makes them anew.
    pub fn give_back(&mut self) {
        self.trips = Vec::new();
        self.stops.iter_mut().for_each(|stops| *stops = Vec::new());
    }

    pub fn start_search(&mut self, table: &Timetable) {
        if self.trips.is_empty() {
            self.trips = (0..table.ridden_trips)
                .map(|trip| Days {
                    runs: table.days(trip),
                    settled_days: [0; SETTLED_STEPS],
                    round_days: [0; ROUND_STEPS],
                    settled_stop: [UNUSED; SETTLED_STEPS],
                    round_stop: [UNUSED; ROUND_STEPS],
                    stop_count: table.stop_count[trip],
                    search: 0,
                    per_stop: false,
                })
                .collect();
        }
        self.stops.iter_mut().for_each(Vec::clear);
        self.search = self.search.wrapping_add(1);
        if self.search == 0 {
            self.trips.iter_mut().for_each(|trip| trip.search = 0);
            self.search = 1;
        }
    }

    /// The days the trip runs on that are not settled at the stop.
    #[inline(always)]
    pub fn open(&self, trip: usize, stop: usize) -> u64 {
        let days = &self.trips[trip];
        if days.search != self.search {
            return days.runs;
        }
        if days.per_stop {
            return days.runs & !self.stops[trip / PART_TRIPS][days.settled_days[0] as usize + stop].settled;
        }
        days.runs & !days.settled_at(stop)
    }

    pub fn parts(&mut self) -> impl ExactSizeIterator<Item = DaysPart<'_>> {
        let search = self.search;
        self.trips.chunks_mut(PART_TRIPS).zip(&mut self.stops).enumerate().map(move |(part, (trips, stops))| {
            DaysPart { first_trip: part * PART_TRIPS, trips, search, stops }
        })
    }
}

impl DaysPart<'_> {
    /// Reaches the trip's stops from this one on with days open there; false if this round had them all.
    pub fn ride(&mut self, trip: usize, stop: usize, new: u64) -> bool {
        let trip = trip - self.first_trip;
        let days = &mut self.trips[trip];
        if days.search != self.search {
            days.search = self.search;
            days.settled_stop = [UNUSED; SETTLED_STEPS];
            days.round_stop = [UNUSED; ROUND_STEPS];
            days.per_stop = false;
        }
        if !days.per_stop {
            if new & !days.round_at(stop) == 0 {
                return false;
            }
            if days.add(stop, new) {
                return true;
            }
            self.spread(trip);
        }
        let days = &self.trips[trip];
        let first = days.settled_days[0] as usize;
        let mut reached = false;
        for stop in &mut self.stops[first + stop..first + usize::from(days.stop_count)] {
            let left = new & !stop.settled & !stop.round;
            if left == 0 {
                break;
            }
            stop.round |= left;
            reached = true;
        }
        reached
    }

    fn spread(&mut self, trip: usize) {
        let first = self.stops.len();
        let days = &mut self.trips[trip];
        for stop in 0..usize::from(days.stop_count) {
            self.stops.push(StopDays { settled: days.settled_at(stop), round: days.round_at(stop) });
        }
        days.per_stop = true;
        days.settled_days[0] = first as u64;
    }

    /// Settles the days the round reached, and adds where they are new.
    pub fn settle(&mut self, trip: usize, pieces: &mut Vec<Piece>) {
        let trip = trip - self.first_trip;
        if !self.trips[trip].per_stop {
            if self.trips[trip].settle(pieces) {
                return;
            }
            self.spread(trip);
        }
        let first = pieces.len();
        let days = &self.trips[trip];
        let from = days.settled_days[0] as usize;
        for (stop, days) in self.stops[from..from + usize::from(days.stop_count)].iter_mut().enumerate() {
            add_piece(pieces, first, days.round & !days.settled, stop as u8);
            *days = StopDays { settled: days.settled | days.round, round: 0 };
        }
        end_pieces(pieces, first, days.stop_count);
    }
}
