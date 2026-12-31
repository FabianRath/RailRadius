//! Which departures of a late round lead on: to a station not found yet, within the rides that are left. By then most
//! stations are found, so few do, and finding them out first takes less time than riding the others.

use std::ops::Range;
use std::sync::atomic::{AtomicBool, AtomicU8, AtomicU64, Ordering::Relaxed};

use super::turn::{Sliding, Turn, for_each_open};
use super::trip_days::TripDays;
use super::{Limits, NOT_FOUND, Reach, raise};
use crate::search::common::PART_TRIPS;
use crate::search::lists::{stop_of, trip_of};
use crate::search::pool::{Pool, lock};
use crate::search::starts::Starts;
use crate::search::timetable::{NOT_LEFT, Timetable};
use crate::search::window::day_shifts;
use crate::time::SECONDS_PER_DAY;

// Rides to a station it takes more than looked for to
const FAR: u8 = u8::MAX;
// Above every trip's stops
const NO_LEAD: u8 = u8::MAX;
const STATIONS_AT_ONCE: usize = if cfg!(test) { 3 } else { 256 };
const SEQUENCES_AT_ONCE: usize = if cfg!(test) { 3 } else { 1 << 11 };
const STOPS_AT_ONCE: usize = if cfg!(test) { 7 } else { 1 << 14 };

#[derive(Default)]
pub struct Leading {
    // Whether the search's rounds only look at departures that lead on by now
    pub limited: bool,
    // Per trip the last stop at which leaving it leads on after the round, to a station not found by then; and directly
    // to one not found before the round, and before the next
    pub useful_until: Vec<u8>,
    pub direct_until: Vec<u8>,
    pub next_direct_until: Vec<u8>,
    next_useful_until: Vec<AtomicU8>,
    // The days on which it does, and up to where the trip's departures have had their turn with them
    pub useful_days: Vec<u64>,
    next_useful_days: Vec<AtomicU64>,
    fed_until: Vec<u8>,
    // Per station how many rides more it takes from there to a station not found, and whether arriving there leads on
    pub rides_to: Vec<AtomicU8>,
    leads: Vec<bool>,
    // Per stop of the sequences how many stops before it the last one is that leads on
    since_lead: Vec<u8>,
    // Per stop of the sequences whether the round catches a trip of it that gets there next
    caught_from: Vec<AtomicBool>,
}

/// What going back a ride from the departures that lead on reads and raises.
struct Leads<'a> {
    table: &'a Timetable,
    limits: &'a Limits,
    days: &'a TripDays,
    departure_open: &'a [AtomicU64],
    // Per trip up to which stop and on which days its departures lead on, and up to where they had their turn before
    useful_until: &'a [u8],
    useful_days: &'a [u64],
    fed_until: &'a [u8],
    // The same for the ride before
    next_until: &'a [AtomicU8],
    next_days: &'a [AtomicU64],
}

impl Reach {
    /// Per station with how many rides more, up to this many, a station not found yet can be reached, by the stop
    /// sequences alone: 0 where it is one itself, FAR where it takes more.
    pub fn count_rides_to(&mut self, table: &Timetable, pool: &mut Pool, starts: &Starts, rides: usize) {
        self.leading.rides_to.clear();
        self.leading.rides_to.extend(self.found_in.iter_mut().map(|round| {
            AtomicU8::new(if *round.get_mut() == NOT_FOUND { 0 } else { FAR })
        }));
        let rides_to = &self.leading.rides_to;
        for ride in 1..=rides as u8 {
            let is_new = AtomicBool::new(false);
            for_each_sequence(table, pool, |stops| {
                let mut leads_on = false;
                for &station in table.sequence_station[stops].iter().rev() {
                    let index = (station & !NOT_LEFT) as usize;
                    let known = rides_to[index].load(Relaxed);
                    // Nobody changes at a start, so no way leads through it
                    if leads_on && known == FAR && !starts.contains(index) {
                        rides_to[index].store(ride, Relaxed);
                        is_new.store(true, Relaxed);
                    }
                    leads_on |= station & NOT_LEFT == 0 && known < ride;
                }
            });
            if !is_new.into_inner() {
                break;
            }
        }
    }

    /// Per trip the last stop at which leaving it leads on: to a station from which it takes at most this many rides
    /// more to reach one not found.
    pub fn find_useful(&mut self, table: &Timetable, pool: &mut Pool, rides: usize) {
        let Leading { leads, since_lead, rides_to, useful_until, .. } = &mut self.leading;
        leads.clear();
        leads.extend(rides_to.iter().map(|rides_to| usize::from(rides_to.load(Relaxed)) <= rides));
        let leads_on = |stop: usize| {
            let station = table.sequence_station[stop];
            station & NOT_LEFT == 0 && leads[station as usize]
        };
        since_lead.resize(table.sequence_station.len(), 0);
        pool.for_each(false, since_lead.chunks_mut(STOPS_AT_ONCE).enumerate(), |_, (chunk, since_leads)| {
            // How many stops ago one led on: what a chunk misses before its own is looked up
            let from = chunk * STOPS_AT_ONCE;
            let before = (from.saturating_sub(usize::from(NO_LEAD))..from).rev().position(leads_on);
            let mut since = before.map_or(NO_LEAD, |stops| stops as u8);
            for (stop, since_lead) in (from..).zip(since_leads) {
                since = if leads_on(stop) { 0 } else { since.saturating_add(1) };
                *since_lead = since;
            }
        });
        useful_until.resize(table.ridden_trips, 0);
        pool.for_each(false, useful_until.chunks_mut(PART_TRIPS).enumerate(), |_, (part, useful_until)| {
            for (trip, useful_until) in (part * PART_TRIPS..).zip(useful_until) {
                let last_stop = table.stop_count[trip] - 1;
                let since = since_lead[table.trip_stations[trip] as usize + usize::from(last_stop)];
                *useful_until = last_stop.saturating_sub(since);
            }
        });
    }

    /// As [`Self::find_useful`] for `rides`, but by the clock: a trip leads on only where a departure that does is
    /// caught, on a day both run and that is not settled there. It goes back from the stations not found, a ride at a
    /// time, and starts from what [`Self::find_useful`] of no rides has just marked, so call that first.
    pub fn go_back_by_time(&mut self, table: &Timetable, pool: &mut Pool, limits: &Limits, rides: usize) {
        self.leading.start_going_back(table);
        for ride in 1..=rides {
            if !self.leading.take_next() {
                break;
            }
            let (turns, leading) = (&self.turns, &self.leading);
            let leads = Leads {
                table,
                limits,
                days: &self.days,
                departure_open: &self.departure_open,
                useful_until: &leading.useful_until,
                useful_days: &leading.useful_days,
                fed_until: &leading.fed_until,
                next_until: &leading.next_useful_until,
                next_days: &leading.next_useful_days,
            };
            let stations = (0..table.station_count).step_by(STATIONS_AT_ONCE);
            pool.for_each(false, stations, |thread, first| {
                let mut turn = lock(&turns[thread]);
                for station in first..(first + STATIONS_AT_ONCE).min(table.station_count) {
                    if (1..=ride).contains(&usize::from(leading.rides_to[station].load(Relaxed))) {
                        turn.feed(&leads, station);
                    }
                }
            });
        }
        self.leading.take_next();
    }

    /// Finds the stations the round's catches reach, before any is ridden: every one not found yet that a caught trip
    /// calls at later, as no stop there is settled on any day.
    pub fn find_stations(&mut self, table: &Timetable, pool: &mut Pool, round: usize) {
        self.leading.caught_from.resize_with(table.sequence_station.len(), AtomicBool::default);
        let (found_in, caught_from) = (&self.found_in, &self.leading.caught_from);
        let find = |station: u32| {
            if station & NOT_LEFT == 0 && found_in[station as usize].load(Relaxed) == NOT_FOUND {
                found_in[station as usize].store(round as u8, Relaxed);
            }
        };
        pool.for_each(false, self.round_cuts(round).iter(), |_, cut| {
            for caught in &cut.catches {
                let place = table.departures.place(caught.position as usize);
                let (trip, next_stop) = (trip_of(place), stop_of(place) + 1);
                let first = table.trip_stations[trip] as usize;
                if table.ends_early(trip) {
                    let end = first + usize::from(table.stop_count[trip]);
                    table.sequence_station[first + next_stop..end].iter().for_each(|&station| find(station));
                } else if !caught_from[first + next_stop].load(Relaxed) {
                    caught_from[first + next_stop].store(true, Relaxed);
                }
            }
        });
        for_each_sequence(table, pool, |stops| {
            let mut caught = false;
            for (caught_here, &station) in caught_from[stops.clone()].iter().zip(&table.sequence_station[stops]) {
                if caught_here.load(Relaxed) {
                    caught_here.store(false, Relaxed);
                    caught = true;
                }
                if caught {
                    find(station);
                }
            }
        });
    }
}

/// The stops of every stop sequence, some sequences at a time on each thread.
fn for_each_sequence(table: &Timetable, pool: &mut Pool, action: impl Fn(Range<usize>) + Sync) {
    let starts = &table.sequence_start;
    let sequences = starts.len() - 1;
    pool.for_each(false, (0..sequences).step_by(SEQUENCES_AT_ONCE), |_, first| {
        for ends in starts[first..=(first + SEQUENCES_AT_ONCE).min(sequences)].windows(2) {
            action(ends[0] as usize..ends[1] as usize);
        }
    });
}

impl Leading {
    /// Starts from the trips that lead directly to a station not found, on all their days.
    fn start_going_back(&mut self, table: &Timetable) {
        self.next_useful_until.clear();
        self.next_useful_until.extend(self.useful_until.iter().map(|&until| AtomicU8::new(until)));
        self.next_useful_days.clear();
        self.next_useful_days.extend(self.useful_until.iter().enumerate().map(|(trip, &until)| {
            AtomicU64::new(if until == 0 { 0 } else { table.days(trip) })
        }));
        self.useful_days.clear();
        self.useful_days.resize(table.ridden_trips, 0);
        self.fed_until.clear();
        self.fed_until.resize(table.ridden_trips, 0);
    }

    /// What the last ride back found counts from now on; false if that is nothing new.
    fn take_next(&mut self) -> bool {
        let trips = self.useful_until.iter_mut().zip(&mut self.useful_days).zip(&mut self.fed_until);
        let next = self.next_useful_until.iter_mut().zip(&mut self.next_useful_days);
        let mut is_new = false;
        for (((until, days), fed), (next_until, next_days)) in trips.zip(next) {
            let (next_until, next_days) = (*next_until.get_mut(), *next_days.get_mut());
            is_new |= *until != next_until || *days != next_days;
            *fed = if *days == next_days { *until } else { 0 };
            (*until, *days) = (next_until, next_days);
        }
        is_new
    }
}

impl Turn {
    /// Raises the limits of the trips that arrive at the station in time for a departure that leads on, and adds the
    /// days on which they do.
    fn feed(&mut self, leads: &Leads, station: usize) {
        let (table, limits) = (leads.table, leads.limits);
        // No departure here waits less; those with check-in wait longer, which the boarding sees to
        let min_wait = table.change_wait(station, limits.min_wait);
        self.waiting.clear();
        for_each_open(leads.departure_open, table.departures.range(station), |position| {
            let place = table.departures.place(position);
            let (trip, stop) = (trip_of(place), stop_of(place));
            if stop < usize::from(leads.useful_until[trip]) && stop >= usize::from(leads.fed_until[trip]) {
                self.waiting.push((table.departures.seconds(position), leads.useful_days[trip]));
            }
        });
        let (Some(&(first, _)), Some(&(last, _))) = (self.waiting.first(), self.waiting.last()) else { return };
        let range = table.arrivals.range(station);
        if range.is_empty() {
            return;
        }
        let ends = (table.arrivals.seconds(range.start), table.arrivals.seconds(range.end - 1));
        for day_shift in day_shifts((first, last), ends, min_wait, limits.max_wait) {
            let shift = day_shift * SECONDS_PER_DAY;
            let mut departures = Sliding::over(&self.waiting, &mut self.from_each_on);
            let from = table.arrivals.first_at(station, (first + shift - limits.max_wait).max(0));
            for position in from..range.end {
                let seconds = table.arrivals.seconds(position) - shift;
                if seconds + min_wait > last {
                    break;
                }
                let place = table.arrivals.place(position);
                let (trip, stop) = (trip_of(place), stop_of(place));
                let (trip_days, known_days) = (table.days(trip), leads.next_days[trip].load(Relaxed));
                let is_within = usize::from(leads.next_until[trip].load(Relaxed)) >= stop;
                if is_within && known_days == trip_days {
                    continue;
                }
                let waiting = departures.days(seconds + min_wait, seconds + limits.max_wait);
                let days = trip_days & table.day_moves.moved(waiting, -day_shift);
                if is_within && days & !known_days == 0 {
                    continue;
                }
                let days = days & leads.days.open(trip, stop);
                if days != 0 {
                    raise(&leads.next_until[trip], stop as u8);
                    leads.next_days[trip].fetch_or(days, Relaxed);
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::days::{Horizon, Mode, ServiceDays};
    use crate::search::build::build;
    use crate::search::columns::{Columns, ColumnsSource};
    use crate::time::NO_LEG;

    #[test]
    fn no_way_to_a_station_not_found_leads_through_the_start() {
        // From station 0 to the start, 1, and from there on to station 2, the only one not found
        let columns = Columns {
            station_count: 3,
            trip_first_event: vec![0, 2, 4],
            ev_station: vec![0, 1, 1, 2],
            ev_dep_sec: vec![28_800, NO_LEG, 30_000, NO_LEG],
            ev_arr_sec: vec![NO_LEG, 29_400, NO_LEG, 30_600],
            no_boarding: vec![0],
            no_alighting: vec![0],
            day_patterns: vec![ServiceDays::every_day()],
            trip_day_pattern: vec![0, 0],
            trip_quality: vec![0, 0],
            regular_departure: vec![u64::MAX],
            ..Columns::default()
        };
        let table = build(&ColumnsSource::new(&columns), 20_000, Mode::Live, Horizon::FourWeeks).unwrap();
        let mut pool = Pool::new(1);
        let mut reach = Reach::new(&table, &pool);
        for (found_in, round) in reach.found_in.iter_mut().zip([1, 0, NOT_FOUND]) {
            *found_in.get_mut() = round;
        }
        reach.count_rides_to(&table, &mut pool, &table.starts(1), 2);
        let rides_to: Vec<u8> = reach.leading.rides_to.iter().map(|rides| rides.load(Relaxed)).collect();
        assert_eq!(rides_to, [FAR, FAR, 0]);
    }
}
