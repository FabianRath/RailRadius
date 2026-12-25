//! A station's turn in the first pass: which of its departures the last round's arrivals catch, and on which days.

use std::ops::Range;
use std::sync::atomic::{AtomicU64, Ordering::Relaxed};

use super::trip_days::TripDays;
use super::{ALL_DAYS, Catch, LastTrips, Limits, Part, Piece};
use crate::search::common::{PART_TRIPS, is_set};
use crate::search::lists::{stop_of, trip_of};
use crate::search::timetable::Timetable;
use crate::time::SECONDS_PER_DAY;

/// What a round only reads while it looks at stations.
#[derive(Clone, Copy)]
pub struct Round<'a> {
    pub table: &'a Timetable,
    pub limits: &'a Limits,
    pub days: &'a TripDays,
    pub parts: &'a [Part],
    pub last: &'a LastTrips,
    // Which round that was
    pub last_round: usize,
    pub departure_open: &'a [AtomicU64],
    pub leads_on: LeadsOn<'a>,
}

/// Which departures a round looks at: all, or those that lead on.
#[derive(Clone, Copy, Default)]
pub struct LeadsOn<'a> {
    // Per trip the stops from which leaving leads nowhere new any more
    pub useful_until: Option<&'a [u8]>,
    // Per trip the days on which one leads on, if known
    pub useful_days: Option<&'a [u32]>,
    // Per trip the stops looked at in this round already
    pub looked_at_until: Option<&'a [u8]>,
}

/// What a station's turn works with.
#[derive(Default)]
pub struct Turn {
    // Its open departures: position, place and days
    departures: Vec<(u32, u32, u32)>,
    // The last round's arrivals by time, position and trip of each, and its seconds and days
    pub places: Vec<(u32, u32)>,
    pub arrivals: Vec<(i32, u32)>,
    // The departures arrivals are wanted for, by time
    pub waiting: Vec<(i32, u32)>,
    pub catches: Vec<Catch>,
    // Room for two Slidings
    pub from_each_on: [Vec<u32>; 2],
}

/// The days of the events between two times that only move on: what those of the first half together have from each on,
/// and what came since.
pub struct Sliding<'a> {
    events: &'a [(i32, u32)],
    from_each_on: &'a mut [u32],
    first: usize,
    next: usize,
    middle: usize,
    since: u32,
}

impl<'a> Sliding<'a> {
    pub fn over(events: &'a [(i32, u32)], room: &'a mut Vec<u32>) -> Sliding<'a> {
        if room.len() < events.len() {
            room.resize(events.len(), 0);
        }
        Sliding { events, from_each_on: &mut room[..events.len()], first: 0, next: 0, middle: 0, since: 0 }
    }

    #[inline(always)]
    pub fn days(&mut self, earliest: i32, latest: i32) -> u32 {
        while self.next < self.events.len() && self.events[self.next].0 <= latest {
            self.since |= self.events[self.next].1;
            self.next += 1;
        }
        while self.first < self.next && self.events[self.first].0 < earliest {
            self.first += 1;
        }
        if self.first < self.middle {
            return self.from_each_on[self.first] | self.since;
        }
        if self.middle < self.next {
            self.turn_over();
            return if self.first < self.middle { self.from_each_on[self.first] } else { 0 };
        }
        self.since
    }

    /// What came since becomes the first half.
    fn turn_over(&mut self) {
        self.middle = self.next;
        self.since = 0;
        let mut days = 0;
        for i in (self.first..self.next).rev() {
            days |= self.events[i].1;
            self.from_each_on[i] = days;
        }
    }
}

/// The bits set from the first position up to before the end.
#[inline(always)]
pub fn for_each_open(words: &[AtomicU64], range: Range<usize>, mut action: impl FnMut(usize)) {
    for word in range.start / 64..range.end.div_ceil(64) {
        let mut bits = words[word].load(Relaxed);
        if word == range.start / 64 {
            bits &= u64::MAX << (range.start % 64);
        }
        if range.end < word * 64 + 64 {
            bits &= (1 << (range.end % 64)) - 1;
        }
        while bits != 0 {
            action(word * 64 + bits.trailing_zeros() as usize);
            bits &= bits - 1;
        }
    }
}

/// The days on which other trains than the trip's arrive in time for a departure of it, given the arrivals with their
/// places.
fn days_of_others<'a>(round: &Round, arrivals: impl Iterator<Item = (&'a (i32, u32), &'a (u32, u32))> + Clone,
                      trip: usize, seconds: i32) -> u32 {
    let limits = round.limits;
    let days_since = |shift: i32, max_wait: i32| {
        let waits = seconds + shift - max_wait..=seconds + shift - limits.min_wait;
        arrivals.clone().filter(|(arrival, place)| {
            waits.contains(&arrival.0) && !round.table.same_train(trip, place.1 as usize)
        }).fold(0, |all, (arrival, _)| all | arrival.1)
    };
    days_since(0, limits.max_wait) | days_since(SECONDS_PER_DAY, limits.overnight_max_wait) << 1 & ALL_DAYS
}

impl Turn {
    /// Lists which departures of the station the last round's arrivals catch on days not settled yet, reading only what
    /// the rounds before settled.
    pub fn board_station(&mut self, round: &Round, station: usize, catches: &mut Vec<Catch>) {
        let (table, limits) = (round.table, round.limits);
        self.open_departures(round, station);
        let count = self.departures.len();
        if count == 0 {
            return;
        }
        let list = &table.departures;
        let seconds = |departure: &(u32, u32, u32)| list.seconds(departure.0 as usize);
        let (first, last) = (seconds(&self.departures[0]), seconds(&self.departures[count - 1]));
        self.find_arrivals(round, station, first, last);
        let Some(&(last_arrival, _)) = self.arrivals.last() else { return };
        let [room, overnight_room] = &mut self.from_each_on;
        let mut same_day = Sliding::over(&self.arrivals, room);
        let mut overnight = Sliding::over(&self.arrivals, overnight_room);
        let mut kept = 0;
        for i in 0..count {
            let (position, place, _) = self.departures[i];
            let seconds = list.seconds(position as usize);
            let today = same_day.days(seconds - limits.max_wait, seconds - limits.min_wait);
            // Few departures are early enough to be waited for since the day before
            let next_day = seconds + SECONDS_PER_DAY;
            let yesterday = if next_day - limits.overnight_max_wait <= last_arrival {
                overnight.days(next_day - limits.overnight_max_wait, next_day - limits.min_wait)
            } else {
                0
            };
            let mut days = today | yesterday << 1 & ALL_DAYS;
            if days != 0 && table.may_meet_itself(trip_of(place), |trip| is_set(&round.last.has, trip)) {
                let arrivals = self.arrivals.iter().zip(&self.places);
                days = days_of_others(round, arrivals, trip_of(place), seconds);
            }
            self.departures[kept] = (position, place, days);
            kept += usize::from(days != 0);
        }
        self.departures.truncate(kept);
        self.catch(round, catches);
    }

    /// Lists the departures with days not settled at their next stop, and closes those without. A loop of its own: its
    /// reads are far apart, and the processor waits for many of them at once.
    fn catch(&self, round: &Round, catches: &mut Vec<Catch>) {
        let (mut word, mut settled) = (0, 0);
        // The first and last word can be another station's too, whose turn may be on another thread
        let close = |word: usize, settled: u64| {
            if settled != 0 {
                round.departure_open[word].fetch_and(!settled, Relaxed);
            }
        };
        for &(position, place, days) in &self.departures {
            let open = round.days.open(trip_of(place), stop_of(place) + 1);
            if open == 0 {
                if position as usize / 64 != word {
                    close(word, settled);
                    (word, settled) = (position as usize / 64, 0);
                }
                settled |= 1 << (position % 64);
            } else if days & open & round.leads_on.useful_days.map_or(ALL_DAYS, |useful| useful[trip_of(place)]) != 0 {
                catches.push(Catch { position, days: days & open });
            }
        }
        close(word, settled);
    }

    /// The station's departures not known as settled, of those the round looks at.
    fn open_departures(&mut self, round: &Round, station: usize) {
        let departures = &mut self.departures;
        departures.clear();
        let LeadsOn { useful_until, looked_at_until, .. } = round.leads_on;
        for_each_open(round.departure_open, round.table.departures.range(station), |position| {
            let place = round.table.departures.place(position);
            let is_before = |until: &[u8]| stop_of(place) < usize::from(until[trip_of(place)]);
            if useful_until.is_none_or(is_before) && !looked_at_until.is_some_and(is_before) {
                departures.push((position as u32, place, 0));
            }
        });
    }

    /// The last round's arrivals at the station while one of the departures between the times can be waited for.
    pub fn find_arrivals(&mut self, round: &Round, station: usize, first: i32, last: i32) {
        let (list, limits, last_trips) = (&round.table.arrivals, round.limits, round.last);
        self.places.clear();
        self.arrivals.clear();
        let end = list.range(station).end;
        let mut from = 0;
        for (shift, max_wait) in [(0, limits.max_wait), (SECONDS_PER_DAY, limits.overnight_max_wait)] {
            let latest = last - limits.min_wait + shift;
            from = list.first_at(station, (first - max_wait + shift).max(0)).max(from);
            let to = if latest < 0 { from } else { list.first_at(station, latest + 1).max(from).min(end) };
            // Without a branch: which of them have rides of the last round is hard to foresee
            let mut kept = self.places.len();
            self.places.resize(kept + to - from, (0, 0));
            for (position, place) in (from..).zip(list.places(from..to)) {
                let trip = trip_of(place);
                self.places[kept] = (position as u32, trip as u32);
                kept += usize::from(is_set(&last_trips.has, trip));
            }
            self.places.truncate(kept);
            from = to;
        }
        let mut kept = 0;
        for i in 0..self.places.len() {
            let (position, trip) = self.places[i];
            let stop = stop_of(list.place(position as usize)) as u8;
            let trip = trip as usize;
            let reaches = |piece: &Piece| piece.from <= stop && stop < piece.to;
            let mut piece = last_trips.first[trip];
            if !reaches(&piece) {
                if piece.last_of_trip {
                    continue;
                }
                let pieces = round.parts[trip / PART_TRIPS].pieces_of(round.last_round, trip % PART_TRIPS);
                let end = pieces.iter().position(|piece| piece.last_of_trip).expect("a last piece");
                let Some(other) = pieces[..=end].iter().copied().find(reaches) else { continue };
                piece = other;
            }
            self.arrivals.push((list.seconds(position as usize), piece.days));
            self.places[kept] = (position, trip as u32);
            kept += 1;
        }
        self.places.truncate(kept);
    }
}
