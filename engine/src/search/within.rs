//! The rounds of a search within a journey limit. No first pass tells what they need: they board whatever may still lead
//! to a station without a path ([`super::bounds`]), and compare a ride with all those of the rounds before it, as a
//! slower journey with fewer changes may have been too long.

use super::boarding::Boardings;
use super::common::{NO_RIDE, bits_of, is_set, set, unset};
use super::pool::unpoisoned;
use super::search::{Scratch, Search, board_cuts};
use super::timetable::NOT_LEFT;

// Boardings before they are ridden: what they reach keeps others from boarding
const RIDDEN_AT_ONCE: usize = if cfg!(test) { 3 } else { 1_000 };
// On several threads: departures and arrivals of the stations a thread takes at a time, how many times it does before
// the boardings are ridden, and after how many rides in the last round the threads are worth waking
const EVENTS_AT_ONCE: usize = if cfg!(test) { 8 } else { 1 << 14 };
const CUTS_PER_THREAD: usize = 4;
const MANY_RIDES: usize = if cfg!(test) { 3 } else { 2_000 };
// From so many rides on, those nothing leads back to any more are dropped before a round
const DROP_UNUSED_FROM: usize = if cfg!(test) { 3 } else { 1 << 20 };

impl Search<'_> {
    pub fn next_round_within(&mut self) -> Vec<u32> {
        let table = self.table;
        if self.scratch.rides.len() >= DROP_UNUSED_FROM {
            self.drop_unused_rides();
        }
        let last_rides = self.scratch.last.count();
        self.scratch.bounds.prepare_round(table, self.round, last_rides);
        if self.round == 0 {
            let departures: Vec<u32> = table.first_departures(&self.scratch.starts).filter(|&position| {
                let place = table.departures.place(position);
                self.scratch.bounds.board_minutes(table.sequence_stop(place)) >= 0
            }).map(|position| position as u32).collect();
            self.board_first(departures.into_iter());
        } else if self.scratch.pool.threads() > 1 && last_rides >= MANY_RIDES {
            self.board_on_all_threads();
        } else {
            self.board_and_ride();
        }
        self.ride_lists(last_rides < MANY_RIDES, true);
        self.find_arrived();
        self.find_open_paths()
    }

    /// Keeps only the rides that a path or the last round's rides lead back to, in their order, and numbers them anew.
    /// Nothing is settled within a limit, so most rides of the earlier rounds lead nowhere.
    fn drop_unused_rides(&mut self) {
        let Scratch { rides, last, paths, work, .. } = &mut *self.scratch;
        let mut used = vec![0u64; rides.len().div_ceil(64)];
        let last_round = last.trips().flat_map(|trip| last.of(trip).map(|ride| ride.number()));
        for mut ride in paths.iter().map(|path| path.ride).chain(last_round) {
            while ride != NO_RIDE && !is_set(&used, ride as usize) {
                set(&mut used, ride as usize);
                ride = rides[ride as usize].previous;
            }
        }
        // How many are used before each word
        let mut count = 0;
        let before: Vec<u32> = used.iter().map(|word| {
            count += word.count_ones();
            count - word.count_ones()
        }).collect();
        let number = |ride: u32| {
            let (word, bit) = (ride as usize / 64, ride % 64);
            before[word] + (used[word] & ((1 << bit) - 1)).count_ones()
        };
        // No ride moves up and they move from the first on, so none is overwritten before it has moved
        for (word, &bits) in used.iter().enumerate() {
            for old in bits_of(word, bits) {
                let mut ride = rides[old];
                if ride.previous != NO_RIDE {
                    ride.previous = number(ride.previous);
                }
                rides[number(old as u32) as usize] = ride;
            }
        }
        rides.truncate(count as usize);
        paths.iter_mut().filter(|path| path.ride != NO_RIDE).for_each(|path| path.ride = number(path.ride));
        last.renumber(number);
        // What it knows is by the old numbers
        work.iter_mut().for_each(|work| unpoisoned(work).chooser.start_search());
    }

    /// The stations the last round's rides call at.
    fn arrived(&self) -> Vec<usize> {
        self.scratch.arrived.iter().enumerate().flat_map(|(word, &bits)| bits_of(word, bits)).collect()
    }

    fn board_and_ride(&mut self) {
        let table = self.table;
        for station in self.arrived() {
            let Scratch { starts, bounds, states, rides, last, work, boardings, .. } = &mut *self.scratch;
            let round = self.query.round(table, starts, last, rides, Some(states));
            let work = unpoisoned(&mut work[0]);
            work.boarder.board_station(&round, station, bounds, &mut boardings[0].all);
            if boardings[0].all.len() >= RIDDEN_AT_ONCE {
                self.ride_first_list();
            }
        }
        self.ride_first_list();
    }

    /// Boards and rides some cuts of the stations at a time: what those reached keeps the next ones' departures from
    /// being boarded.
    fn board_on_all_threads(&mut self) {
        let table = self.table;
        let mut cuts = vec![Vec::new()];
        let mut events = 0;
        for station in self.arrived().into_iter().filter(|&station| self.scratch.bounds.feed_minutes(station) >= 0) {
            cuts.last_mut().expect("a cut").push(station);
            events += table.departures.range(station).len() + table.arrivals.range(station).len();
            if events >= EVENTS_AT_ONCE {
                cuts.push(Vec::new());
                events = 0;
            }
        }
        let threads = self.scratch.pool.threads();
        for cuts in cuts.chunks(threads * CUTS_PER_THREAD) {
            let Scratch { pool, starts, bounds, states, rides, last, work, boardings, .. } = &mut *self.scratch;
            let round = self.query.round(table, starts, last, rides, Some(states));
            board_cuts(pool, work, boardings, cuts, |boarder, cut, boardings| {
                cut.iter().for_each(|&station| boarder.board_station(&round, station, bounds, boardings));
            });
            self.ride_lists(false, false);
            self.scratch.boardings.iter_mut().for_each(Boardings::clear);
        }
    }

    /// Notes the stations the round's rides call at.
    fn find_arrived(&mut self) {
        let table = self.table;
        let Scratch { starts, arrived, last, .. } = &mut *self.scratch;
        arrived.fill(0);
        for trip in last.trips() {
            let (from, to) = last.of(trip).fold((u8::MAX, 0), |(from, to), ride| {
                (from.min(ride.first_stop), to.max(ride.end_stop))
            });
            let first = table.trip_stations[trip] as usize;
            for &station in &table.sequence_station[first + usize::from(from)..first + usize::from(to)] {
                if station & NOT_LEFT == 0 {
                    set(arrived, station as usize);
                }
            }
        }
        starts.stations().for_each(|start| unset(arrived, start));
    }

    /// Gives the stations the round's rides reach within the limit, and that have no path, theirs.
    fn find_open_paths(&mut self) -> Vec<u32> {
        let open = self.arrived().into_iter().filter(|&station| self.scratch.bounds.is_open(station));
        let stations: Vec<u32> = open.map(|station| station as u32).collect();
        let found = self.find_paths(&stations);
        found.iter().for_each(|&station| self.scratch.bounds.close(station as usize));
        found
    }
}
