//! The timetable a search rides, for one mode and horizon: only the trips that run in them, and per station its
//! departures and arrivals in time order. Nothing is kept per event but its place in those two lists: a ride never
//! needs a time, as it is described by its journey's start.
//!
//! A trip here is a part of one that a ride can stay on, all of it for most; the parts of one follow each other. Trips
//! kept only as twins (their days count for a ride at the same times) come last and are never ridden.

use std::ops::Range;

use super::common::is_set;
use super::lists::{EventList, place, stop_of, trip_of};
use crate::days::Horizon;

/// Marks a stop of a sequence that a ride does not get to, or where passengers may not leave the trip.
pub const NOT_LEFT: u32 = 1 << 31;
pub const DATES_PER_WORD: u32 = u64::BITS;

pub struct Timetable {
    pub horizon: Horizon,
    pub station_count: usize,
    pub ridden_trips: usize,
    pub stop_count: Vec<u8>,
    // The file's trip and the event of the first stop
    pub trip_id: Vec<u32>,
    pub trip_event: Vec<u32>,
    pub trip_pattern: Vec<u16>,
    // Per day pattern the days a search compares, as the horizon's mask
    pub pattern_days: Vec<u64>,
    // Its dates from today on: words of 64 days up to its last one, but over four weeks one word each. Where each
    // pattern's start, one more for the end, and the most any has
    pub pattern_dates: Vec<u64>,
    pub pattern_start: Vec<u32>,
    pub date_words: usize,
    // Where the trip's stations are in the sequences
    pub trip_stations: Vec<u32>,
    // Some with NOT_LEFT
    pub sequence_station: Vec<u32>,
    // Per stop of the sequences minutes at its arrival and departure: no ride between two stops is shorter than theirs
    // are apart
    pub sequence_minutes: Vec<(u16, u16)>,
    // Where each stop sequence starts, one more for the end
    pub sequence_start: Vec<u32>,
    pub estimated: Vec<u64>,
    // Bits: trips that end before their stop sequence does, and trains that call at a station twice
    pub ends_early: Vec<u64>,
    pub returning: Vec<u64>,
    pub departures: EventList,
    pub arrivals: EventList,
    // Places whose running minutes are off their clock: minutes to add to the clock, for the arrival and departure
    pub off_clock: Vec<(u32, i16, i16)>,
    // What only twins need: departures and arrivals that are not ridden, at the time of one that is
    pub shadow_departures: EventList,
    pub shadow_arrivals: EventList,
    // Places no leg leads to, though not a trip's first
    pub gaps: Vec<u32>,
}

impl Timetable {
    /// One without trips, whose lists have no counts yet.
    pub fn empty(station_count: usize, horizon: Horizon) -> Timetable {
        Timetable {
            horizon,
            station_count,
            ridden_trips: 0,
            stop_count: Vec::new(),
            trip_id: Vec::new(),
            trip_event: Vec::new(),
            trip_pattern: Vec::new(),
            pattern_days: Vec::new(),
            pattern_dates: Vec::new(),
            pattern_start: vec![0],
            date_words: 0,
            trip_stations: Vec::new(),
            sequence_station: Vec::new(),
            sequence_minutes: Vec::new(),
            sequence_start: Vec::new(),
            estimated: Vec::new(),
            ends_early: Vec::new(),
            returning: Vec::new(),
            departures: EventList::counting(station_count),
            arrivals: EventList::counting(station_count),
            off_clock: Vec::new(),
            shadow_departures: EventList::default(),
            shadow_arrivals: EventList::default(),
            gaps: Vec::new(),
        }
    }

    /// The days the search compares the trip by.
    #[inline(always)]
    pub fn days(&self, trip: usize) -> u64 {
        self.pattern_days[usize::from(self.trip_pattern[trip])]
    }

    /// The words of the day pattern's dates from today on.
    pub fn pattern_words(&self, pattern: usize) -> &[u64] {
        &self.pattern_dates[self.pattern_start[pattern] as usize..self.pattern_start[pattern + 1] as usize]
    }

    /// A word of the trip's dates from today on.
    fn dates(&self, trip: usize, word: usize) -> u64 {
        self.pattern_words(usize::from(self.trip_pattern[trip])).get(word).copied().unwrap_or(0)
    }

    /// After so many words the ride between two list positions has no more dates.
    pub fn ride_words(&self, departure: usize, arrival: usize) -> usize {
        if self.departures.may_have_twin(departure) && self.arrivals.may_have_twin(arrival) {
            return self.date_words;
        }
        self.pattern_words(usize::from(self.trip_pattern[trip_of(self.departures.place(departure))])).len()
    }

    /// The minute the departure leaves at, on its trip's running minutes.
    pub fn departure_minute(&self, position: usize) -> i32 {
        self.departures.minute(position) + self.departure_off_clock(position)
    }

    /// The minute of the arrival, on its trip's running minutes.
    pub fn arrival_minute(&self, position: usize) -> i32 {
        self.arrivals.minute(position) + self.arrival_off_clock(position)
    }

    /// Running minutes less clock minutes at the departure.
    #[inline(always)]
    pub fn departure_off_clock(&self, position: usize) -> i32 {
        let list = &self.departures;
        if list.off_clock(position) { self.off_clock_minutes(list.place(position)).1 } else { 0 }
    }

    /// Running minutes less clock minutes at the arrival.
    #[inline(always)]
    pub fn arrival_off_clock(&self, position: usize) -> i32 {
        let list = &self.arrivals;
        if list.off_clock(position) { self.off_clock_minutes(list.place(position)).0 } else { 0 }
    }

    fn off_clock_minutes(&self, place: u32) -> (i32, i32) {
        let at = self.off_clock.binary_search_by_key(&place, |entry| entry.0).expect("an off-clock place");
        (i32::from(self.off_clock[at].1), i32::from(self.off_clock[at].2))
    }

    pub fn same_train(&self, trip: usize, other: usize) -> bool {
        self.trip_id[trip] == self.trip_id[other]
    }

    /// Whether changing onto the trip could be changing onto the train one arrives with, which the search never does:
    /// a train that calls at a station twice, of which a part was ridden.
    #[inline(always)]
    pub fn may_meet_itself(&self, trip: usize, was_ridden: impl Fn(usize) -> bool) -> bool {
        self.returns(trip) && {
            let before = (0..trip).rev().take_while(|&other| self.same_train(trip, other));
            let after = (trip..self.ridden_trips).take_while(|&other| self.same_train(trip, other));
            before.chain(after).any(was_ridden)
        }
    }

    /// Whether the trip's train calls at a station twice.
    #[inline(always)]
    pub fn returns(&self, trip: usize) -> bool {
        is_set(&self.returning, trip)
    }

    /// Whether a ride has to leave the trip before the end of its stop sequence.
    pub fn ends_early(&self, trip: usize) -> bool {
        is_set(&self.ends_early, trip)
    }

    pub fn is_estimated(&self, trip: usize) -> bool {
        is_set(&self.estimated, trip)
    }

    /// Where the place is in the sequences.
    #[inline(always)]
    pub fn sequence_stop(&self, place: u32) -> usize {
        self.trip_stations[trip_of(place)] as usize + stop_of(place)
    }

    pub fn station(&self, place: u32) -> usize {
        (self.sequence_station[self.sequence_stop(place)] & !NOT_LEFT) as usize
    }

    /// The file's event of a place.
    pub fn event(&self, place: u32) -> usize {
        self.trip_event[trip_of(place)] as usize + stop_of(place)
    }

    /// A word of the dates of the ride between two list positions: its trip's and those of every trip with a ride at
    /// the same times.
    fn ride_dates(&self, departure: usize, arrival: usize, boards: Range<usize>, alights: Range<usize>, word: usize)
                  -> u64 {
        let (own_board, own_alight) = (self.departures.place(departure), self.arrivals.place(arrival));
        // The trip itself counts also when it passes the alight station before
        let mut dates = self.dates(trip_of(own_board), word);
        let mut count = |board: u32, alight: u32| {
            // The parts of a trip follow each other, so most pairs show at once that they are of two
            let (trip, other) = (trip_of(board), trip_of(alight));
            if other.wrapping_sub(trip) < usize::from(u8::MAX) && board != own_board && self.same_train(trip, other)
                && self.station(board) == self.station(own_board) && self.station(alight) == self.station(own_alight)
                && self.first_visit(board, alight)
            {
                dates |= self.dates(trip, word);
            }
        };
        // A train's parts follow each other, so the places after its own are the only ones it can leave at
        let mut first = alights.start;
        for board in self.departures.places(boards.clone()) {
            while first < alights.end && self.arrivals.place(first) <= board {
                first += 1;
            }
            self.arrivals.places(first..alights.end)
                .take_while(|&alight| self.same_train(trip_of(alight), trip_of(board)))
                .for_each(|alight| count(board, alight));
        }
        if !self.departures.may_have_shadow(departure) && !self.arrivals.may_have_shadow(arrival) {
            return dates;
        }
        let (board_station, alight_station) = (self.station(own_board), self.station(own_alight));
        let (shadow_departures, shadow_arrivals) = (&self.shadow_departures, &self.shadow_arrivals);
        let shadow_boards = shadow_departures.at(board_station, self.departures.seconds(departure));
        let shadow_alights = shadow_arrivals.at(alight_station, self.arrivals.seconds(arrival));
        for board in shadow_departures.places(shadow_boards) {
            self.arrivals.places(alights.clone()).for_each(|alight| count(board, alight));
            shadow_arrivals.places(shadow_alights.clone()).for_each(|alight| count(board, alight));
        }
        for board in self.departures.places(boards) {
            shadow_arrivals.places(shadow_alights.clone()).for_each(|alight| count(board, alight));
        }
        dates
    }

    /// Whether a train boarded at one place reaches the other's station there first, without a missing leg between.
    fn first_visit(&self, board: u32, alight: u32) -> bool {
        if alight <= board {
            return false;
        }
        let station = self.station(alight);
        let (mut trip, mut stop) = (trip_of(board), stop_of(board));
        loop {
            stop += 1;
            // On to the next part of the train
            if stop == usize::from(self.stop_count[trip]) {
                (trip, stop) = (trip + 1, 0);
            }
            let next = place(trip, stop);
            if self.gaps.binary_search(&next).is_ok() {
                return false;
            }
            if self.station(next) == station {
                return next == alight;
            }
        }
    }
}

/// Dates of rides asked for lately: every train with a ride at the same times has the same.
#[derive(Default)]
pub struct KnownRides {
    rides: Vec<KnownRide>,
}

#[derive(Clone, Copy)]
struct KnownRide {
    // Where the events at the ride's times start in the departures and arrivals, and which word it is
    board: u32,
    alight: u32,
    word: u32,
    dates: u64,
}

const NO_KNOWN_RIDE: KnownRide = KnownRide { board: u32::MAX, alight: u32::MAX, word: 0, dates: 0 };
// Several stations' rides, and fewer for a small timetable: a power of two
const MOST_KNOWN_RIDES: usize = 1 << 12;

impl KnownRides {
    pub fn start_search(&mut self, table: &Timetable) {
        self.rides.clear();
        self.rides.resize(table.ridden_trips.next_power_of_two().min(MOST_KNOWN_RIDES), NO_KNOWN_RIDE);
    }

    /// The dates of the ride between two list positions, one word's worth from this many days after today on: its
    /// trip's and those of every trip with a ride at the same times.
    pub fn dates(&mut self, table: &Timetable, departure: usize, arrival: usize, from_day: u32) -> u64 {
        let (word, shift) = ((from_day / DATES_PER_WORD) as usize, from_day % DATES_PER_WORD);
        let mut dates = 0;
        if word < table.date_words {
            dates = self.word(table, departure, arrival, word) >> shift;
        }
        if shift > 0 && word + 1 < table.date_words {
            dates |= self.word(table, departure, arrival, word + 1) << (DATES_PER_WORD - shift);
        }
        dates
    }

    fn word(&mut self, table: &Timetable, departure: usize, arrival: usize, word: usize) -> u64 {
        let trip = trip_of(table.departures.place(departure));
        if !table.departures.may_have_twin(departure) || !table.arrivals.may_have_twin(arrival) {
            return table.dates(trip, word);
        }
        let boards = table.departures.same_time(table.station(table.departures.place(departure)), departure);
        let alights = table.arrivals.same_time(table.station(table.arrivals.place(arrival)), arrival);
        let returns = table.returns(trip);
        let (board, alight, word_index) = (boards.start as u32, alights.start as u32, word as u32);
        let mut known = KnownRide { board, alight, word: word_index, dates: 0 };
        let slot = (known.board.wrapping_mul(31) ^ known.alight ^ known.word << 8) as usize & (self.rides.len() - 1);
        let before = self.rides[slot];
        if (before.board, before.alight, before.word) == (known.board, known.alight, known.word) && !returns {
            return before.dates;
        }
        known.dates = table.ride_dates(departure, arrival, boards, alights, word);
        if !returns {
            self.rides[slot] = known;
        }
        known.dates
    }
}
