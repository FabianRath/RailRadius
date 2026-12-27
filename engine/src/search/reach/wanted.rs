//! The second pass, backwards: of all a search could catch, only what a path to a station in the round that found it
//! needs. In large searches that leaves 2 to 6 % of the departures.

use std::sync::atomic::{AtomicU8, Ordering::Relaxed};

use super::turn::{LeadsOn, Round, Sliding, Turn};
use super::{Catch, Cut, FEW_TRIPS, Limits, Reach, raise};
use crate::search::common::{PART_TRIPS, PART_WORDS, make_room, set};
use crate::search::lists::{stop_of, trip_of};
use crate::search::pool::Pool;
use crate::search::timetable::Timetable;
use crate::search::window::day_shifts;
use crate::time::SECONDS_PER_DAY;

/// A station's catches and the arrivals they wait for.
pub struct Wanted<'a> {
    pub catches: &'a [Catch],
    pub arrivals: &'a [u32],
}

fn clear(values: &mut [AtomicU8]) {
    values.iter_mut().for_each(|value| *value.get_mut() = 0);
}

impl Reach {
    /// Drops the catches that no path to a station in the round that found it needs, and lists the first departures one
    /// needs.
    pub fn keep_wanted(&mut self, table: &Timetable, pool: &mut Pool, start: usize, limits: &Limits) {
        let rounds = self.round_cuts.len() - 1;
        clear(&mut self.wanted_until);
        for (part, wanted) in self.parts.iter().zip(self.wanted_until.chunks_mut(PART_TRIPS)) {
            part.rows_of(rounds - 1).iter().for_each(|row| *wanted[usize::from(row.trip)].get_mut() = row.target);
        }
        for round in (1..rounds).rev() {
            let few = self.parts.iter().map(|part| part.rows_of(round).len()).sum::<usize>() < FEW_TRIPS;
            self.recall_round(pool, round - 1, few);
            let view = Round {
                table,
                limits,
                days: &self.days,
                parts: &self.parts,
                last: &self.last,
                last_round: round - 1,
                departure_open: &self.departure_open,
                leads_on: LeadsOn::default(),
            };
            let (turns, wanted, wanted_before) = (&self.turns, &self.wanted_until, &self.wanted_before);
            let cuts = &mut self.cuts[self.round_cuts[round]..self.round_cuts[round + 1]];
            pool.for_each(few, cuts.iter_mut(), |thread, cut| {
                let mut turn = turns[thread].lock().unwrap_or_else(|poisoned| poisoned.into_inner());
                cut.catches.retain(|caught| {
                    let place = table.departures.place(caught.position as usize);
                    stop_of(place) < usize::from(wanted[trip_of(place)].load(Relaxed))
                });
                let mut arrivals = std::mem::take(&mut cut.arrivals);
                cut.for_each_station(table, |station, catches| {
                    turn.want_arrivals(&view, station, catches, wanted_before, &mut arrivals);
                });
                cut.arrivals = arrivals;
            });
            std::mem::swap(&mut self.wanted_until, &mut self.wanted_before);
        }
        self.first_departures.clear();
        self.first_departures.extend(table.departures.range(start).map(|position| position as u32).filter(|&position| {
            let place = table.departures.place(position as usize);
            stop_of(place) < usize::from(self.wanted_until[trip_of(place)].load(Relaxed))
        }));
    }

    /// Makes an earlier round the last one again, and wants of its trips what leads to the stations it found.
    fn recall_round(&mut self, pool: &mut Pool, round: usize, few: bool) {
        let parts = self.parts.iter().zip(self.last.first.chunks_mut(PART_TRIPS))
            .zip(self.last.has.chunks_mut(PART_WORDS)).zip(self.wanted_before.chunks_mut(PART_TRIPS));
        pool.for_each(few, parts, |_, (((part, piece), has), wanted)| {
            has.fill(0);
            clear(wanted);
            for row in part.rows_of(round) {
                let trip = usize::from(row.trip);
                piece[trip] = part.pieces[row.first_piece as usize];
                set(has, trip);
                *wanted[trip].get_mut() = row.target;
            }
        });
    }
}

impl Cut {
    /// Each station's catches and the arrivals they wait for.
    pub fn for_each_wanted(&self, table: &Timetable, mut action: impl FnMut(Wanted)) {
        let mut rest = &self.arrivals[..];
        self.for_each_station(table, |station, catches| {
            let count = rest.partition_point(|&position| position < table.arrivals.start[station + 1]);
            action(Wanted { catches, arrivals: &rest[..count] });
            rest = &rest[count..];
        });
    }

    /// Each station's catches.
    fn for_each_station(&self, table: &Timetable, mut action: impl FnMut(usize, &[Catch])) {
        let starts = &table.departures.start;
        let (mut station, mut rest) = (0, &self.catches[..]);
        while let Some(first) = rest.first() {
            station += starts[station + 1..].partition_point(|&start| start <= first.position);
            let count = rest.partition_point(|caught| caught.position < starts[station + 1]);
            action(station, &rest[..count]);
            rest = &rest[count..];
        }
    }
}

impl Turn {
    /// Lists the last round's arrivals at the station that one of the catches waits for, and wants their trips.
    fn want_arrivals(&mut self, round: &Round, station: usize, catches: &[Catch], wanted: &[AtomicU8],
                     arrivals: &mut Vec<u32>) {
        let (table, limits) = (round.table, round.limits);
        let seconds = |caught: &Catch| table.departures.seconds(caught.position as usize);
        let (first, last) = (seconds(&catches[0]), seconds(&catches[catches.len() - 1]));
        self.find_arrivals(round, station, first, last);
        self.waiting.clear();
        self.waiting.extend(catches.iter().map(|caught| (seconds(caught), caught.days)));
        // Per arrival the days of its trip with which one of the catches waits for it
        self.waited.clear();
        self.waited.resize(self.arrivals.len(), 0);
        let ends = |arrivals: &[(i32, u64)]| Some((arrivals.first()?.0, arrivals.last()?.0));
        let Some(ends) = ends(&self.arrivals) else { return };
        for day_shift in day_shifts((first, last), ends, limits.min_wait, limits.max_wait) {
            let shifted = day_shift * SECONDS_PER_DAY;
            let mut departures = Sliding::over(&self.waiting, &mut self.from_each_on);
            for (&(seconds, _), waited) in self.arrivals.iter().zip(&mut self.waited) {
                let arrival = seconds - shifted;
                if arrival + limits.min_wait > last {
                    break;
                }
                let days = departures.days(arrival + limits.min_wait, arrival + limits.max_wait);
                *waited |= table.horizon.moved(days, -day_shift);
            }
        }
        for ((&(position, trip), &(_, days)), &waited) in self.places.iter().zip(&self.arrivals).zip(&self.waited) {
            if days & waited != 0 {
                raise(&wanted[trip as usize], stop_of(table.arrivals.place(position as usize)) as u8);
                make_room(arrivals);
                arrivals.push(position);
            }
        }
    }
}
