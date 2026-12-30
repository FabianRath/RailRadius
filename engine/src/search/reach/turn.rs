//! A station's turn in the first pass: which of its departures the last round's arrivals catch, and on which days.

use std::ops::{Range, RangeInclusive};
use std::sync::atomic::{AtomicU64, Ordering::Relaxed};

use super::trip_days::TripDays;
use super::{Catch, LastTrips, Limits, Part, Piece};
use crate::search::common::{PART_TRIPS, bits_of, is_set};
use crate::search::lists::{stop_of, trip_of};
use crate::search::timetable::Timetable;
use crate::search::window::day_shifts;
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
    pub useful_days: Option<&'a [u64]>,
    // Per trip the stops looked at in this round already
    pub looked_at_until: Option<&'a [u8]>,
}

/// What a station's turn works with.
#[derive(Default)]
pub struct Turn {
    // Its open departures: position, place and days
    departures: Vec<(u32, u32, u64)>,
    // The last round's arrivals by time, position and place of each, and its seconds and days
    pub places: Vec<(u32, u32)>,
    pub arrivals: Vec<(i32, u64)>,
    // Those as the departures of one phase of the clocks may change from them (`Phases`): their days moved already
    of_phase: Vec<(i32, u64)>,
    // The departures arrivals are wanted for, by time
    pub waiting: Vec<(i32, u64)>,
    pub waited: Vec<u64>,
    pub catches: Vec<Catch>,
    // Room for a Sliding
    pub from_each_on: Vec<u64>,
}

/// The days of the events between two times that only move on: what those of the first half together have from each on,
/// and what came since.
pub struct Sliding<'a> {
    events: &'a [(i32, u64)],
    from_each_on: &'a mut [u64],
    first: usize,
    next: usize,
    middle: usize,
    since: u64,
}

impl<'a> Sliding<'a> {
    pub fn over(events: &'a [(i32, u64)], room: &'a mut Vec<u64>) -> Sliding<'a> {
        if room.len() < events.len() {
            room.resize(events.len(), 0);
        }
        Sliding { events, from_each_on: &mut room[..events.len()], first: 0, next: 0, middle: 0, since: 0 }
    }

    #[inline(always)]
    pub fn days(&mut self, earliest: i32, latest: i32) -> u64 {
        while self.next < self.events.len() && self.events[self.next].0 <= latest {
            self.since |= self.events[self.next].1;
            self.next += 1;
        }
        while self.first < self.next && self.events[self.first].0 < earliest {
            self.first += 1;
        }
        // The first half is used up: what came since takes its place
        if self.first >= self.middle {
            self.turn_over();
        }
        if self.first < self.middle { self.from_each_on[self.first] | self.since } else { 0 }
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
        bits_of(word, bits).for_each(&mut action);
    }
}

/// The days on which other trains than the trip's run arrive in time for a departure of it at the station, given the
/// arrivals and their places.
fn days_of_others(round: &Round, arrivals: &[(i32, u64)], places: &[(u32, u32)], station: usize,
                  (position, place): (u32, u32), shifts: RangeInclusive<i32>) -> u64 {
    let (table, limits) = (round.table, round.limits);
    let trip = trip_of(place);
    let phase = Some(table.trip_phase[trip]);
    let min_wait = table.wait_onto(station, place, limits.min_wait);
    let seconds = table.departures.seconds(position as usize);
    let days_of_shift = |day_shift: i32| {
        let departure = seconds + day_shift * SECONDS_PER_DAY;
        let waits = departure - limits.max_wait..=departure - min_wait;
        arrivals.iter().zip(places).filter(|&(&(arrived, _), &(_, place))| {
            // The trip's run of another service day is another train
            waits.contains(&arrived) && !(day_shift == 0 && table.same_train(trip, trip_of(place)))
        }).fold(0, |all, (&(_, days), &(_, place))| {
            let changes = table.change_days(station, trip_of(place), phase, day_shift);
            all | table.day_moves.moved(days, day_shift) & changes
        })
    };
    shifts.fold(0, |all, day_shift| all | days_of_shift(day_shift))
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
        let seconds = |departure: &(u32, u32, u64)| list.seconds(departure.0 as usize);
        let (first, last) = (seconds(&self.departures[0]), seconds(&self.departures[count - 1]));
        let Some((first_arrival, last_arrival)) = self.find_arrivals(round, station, first, last) else { return };
        let min_wait = table.change_wait(station, limits.min_wait);
        let shifts = day_shifts((first, last), (first_arrival, last_arrival), min_wait, limits.max_wait);
        // The departures with check-in wait longer: each least wait on its own, as its departures come in time order
        let waits = table.waits_at(station, limits.min_wait);
        let several = waits.clone().nth(1).is_some();
        for (min_wait, phase) in waits.flat_map(|wait| {
            table.phases.of_departures(station, table.date_words).map(move |phase| (wait, phase))
        }) {
            for day_shift in shifts.clone() {
                // Few departures are early or late enough to be waited for across service days
                let shifted = day_shift * SECONDS_PER_DAY;
                let from = self.departures.partition_point(|departure| {
                    seconds(departure) + shifted - min_wait < first_arrival
                });
                if let Some(phase) = phase {
                    self.restrict_arrivals(round, station, phase, day_shift);
                }
                let events = if phase.is_some() { &self.of_phase } else { &self.arrivals };
                let mut arrivals = Sliding::over(events, &mut self.from_each_on);
                for departure in &mut self.departures[from..] {
                    let seconds = list.seconds(departure.0 as usize) + shifted;
                    if seconds - limits.max_wait > last_arrival {
                        break;
                    }
                    if phase.is_some_and(|phase| table.trip_phase[trip_of(departure.1)] != phase)
                        || several && table.wait_onto(station, departure.1, limits.min_wait) != min_wait
                    {
                        continue;
                    }
                    let days = arrivals.days(seconds - limits.max_wait, seconds - min_wait);
                    departure.2 |= if phase.is_some() { days } else { table.day_moves.moved(days, day_shift) };
                }
            }
        }
        let mut kept = 0;
        for i in 0..count {
            let (position, place, mut days) = self.departures[i];
            if days != 0 && table.may_meet_itself(trip_of(place), |trip| is_set(&round.last.has, trip)) {
                let departure = (position, place);
                days = days_of_others(round, &self.arrivals, &self.places, station, departure, shifts.clone());
            }
            self.departures[kept] = (position, place, days);
            kept += usize::from(days != 0);
        }
        self.departures.truncate(kept);
        self.catch(round, catches);
    }

    /// Fills `of_phase` with the arrivals as a departure of the phase `day_shift` service days later may change from
    /// them.
    fn restrict_arrivals(&mut self, round: &Round, station: usize, phase: u8, day_shift: i32) {
        let table = round.table;
        self.of_phase.clear();
        self.of_phase.extend(self.arrivals.iter().zip(&self.places).map(|(&(seconds, days), &(_, place))| {
            let changes = table.change_days(station, trip_of(place), Some(phase), day_shift);
            (seconds, table.day_moves.moved(days, day_shift) & changes)
        }));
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
            } else if days & open & round.leads_on.useful_days.map_or(u64::MAX, |useful| useful[trip_of(place)]) != 0 {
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
    /// Answers the seconds of the first and the last of them, or None if there is none.
    pub fn find_arrivals(&mut self, round: &Round, station: usize, first: i32, last: i32) -> Option<(i32, i32)> {
        let (list, limits, last_trips) = (&round.table.arrivals, round.limits, round.last);
        let min_wait = round.table.change_wait(station, limits.min_wait);
        self.places.clear();
        self.arrivals.clear();
        let range = list.range(station);
        if range.is_empty() {
            return None;
        }
        let ends = (list.seconds(range.start), list.seconds(range.end - 1));
        let mut from = 0;
        // By rising number of days, so by rising time
        for day_shift in day_shifts((first, last), ends, min_wait, limits.max_wait) {
            let shifted = day_shift * SECONDS_PER_DAY;
            let latest = last - min_wait + shifted;
            from = list.first_at(station, (first - limits.max_wait + shifted).max(0)).max(from);
            let to = if latest < 0 { from } else { list.first_at(station, latest + 1).max(from) };
            // Without a branch: which of them have rides of the last round is hard to foresee
            let mut kept = self.places.len();
            self.places.resize(kept + to - from, (0, 0));
            for (position, place) in (from..).zip(list.places(from..to)) {
                self.places[kept] = (position as u32, place);
                kept += usize::from(is_set(&last_trips.has, trip_of(place)));
            }
            self.places.truncate(kept);
            from = to;
        }
        let mut kept = 0;
        for i in 0..self.places.len() {
            let (position, place) = self.places[i];
            let (trip, stop) = (trip_of(place), stop_of(place) as u8);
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
            self.places[kept] = (position, place);
            kept += 1;
        }
        self.places.truncate(kept);
        Some((self.arrivals.first()?.0, self.arrivals.last()?.0))
    }
}
