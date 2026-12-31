//! Each station's path with the fewest changes, round by round, one per change. A ride is its departure, the ride
//! before it, where that one was left and its journey's start; arrivals are read back from the rides of the last round
//! when a station needs them.
//!
//! Without a journey limit, [`Reach`] first finds which departures such paths need, by days alone. The rounds here then
//! look at those only: a day a stop was reached on in an earlier round is settled there, as whatever follows depends
//! only on the stop and the day. Within a limit a search goes without that pass ([`super::within`]).

use std::sync::Mutex;

use super::boarding::{Boarder, Boardings, Round};
use super::bounds::Bounds;
use super::choice::Chooser;
use super::common::{NO_RIDE, PART_TRIPS, PART_WORDS, make_room};
use super::frequency::Frequency;
use super::lists::trip_of;
use super::pool::{Pool, into_lanes, lock, unpoisoned};
use super::reach::{Limits, Reach};
use super::rides::{Boarding, LastRides, MAX_RIDES, Ride};
use super::starts::Starts;
use super::state::TripStates;
use super::timetable::Timetable;
use crate::time::SECONDS_PER_MINUTE;

// Less than this isn't worth waking a thread for
const FEW_CATCHES: usize = if cfg!(test) { 2 } else { 1_000 };
const FEW_ARRIVALS: usize = if cfg!(test) { 5 } else { 20_000 };
const STATIONS_AT_ONCE: usize = if cfg!(test) { 2 } else { 32 };

// WebAssembly's memory never shrinks, so what one pass is done with is worth another's use. Natively it would go back
// to the system, and getting it again costs more than it is worth
const GIVES_BACK: bool = cfg!(target_arch = "wasm32");

/// What to search: from which station or city ([`Timetable::starts`]), waiting how long at each change, with how many
/// changes at most, and how many minutes a journey may take if there is a limit.
#[derive(Clone, Copy)]
pub struct Query {
    pub start: usize,
    pub min_wait_minutes: i32,
    pub max_wait_minutes: i32,
    pub max_transfers: usize,
    pub max_journey_minutes: Option<i32>,
}

/// A station's path: its last ride, where it is left, its minutes, and how often there is one like it.
#[derive(Clone, Copy)]
pub struct Path {
    pub ride: u32,
    pub arrival: u32,
    pub minutes: u16,
    pub transfers: u8,
    pub frequency: Frequency,
}

const NO_FREQUENCY: Frequency = Frequency { days: 0, covered_days: 0, departures: 0 };
const NO_PATH: Path =
    Path { ride: NO_RIDE, arrival: 0, minutes: 0, transfers: u8::MAX, frequency: NO_FREQUENCY };

/// One thread's room for a station.
#[derive(Default)]
pub struct Work {
    pub boarder: Boarder,
    pub chooser: Chooser,
}

/// Everything a search writes, sized for one timetable and kept for the next search.
pub struct Scratch {
    pub pool: Pool,
    pub starts: Starts,
    // Made for the first search that needs it
    reach: Option<Reach>,
    pub bounds: Bounds,
    // Bits: within a journey limit, the stations the last round's rides call at
    pub arrived: Vec<u64>,
    pub states: TripStates,
    pub rides: Vec<Ride>,
    pub last: LastRides,
    // Bits: trips ridden in this round
    touched: Vec<u64>,
    pub paths: Vec<Path>,
    // One per thread, and the boardings of each cut of the round's stations
    pub work: Vec<Mutex<Work>>,
    pub boardings: Vec<Boardings>,
}

impl Scratch {
    /// Room for searches on this many threads.
    pub fn new(table: &Timetable, threads: usize) -> Scratch {
        let pool = Pool::new(threads);
        let trips = table.ridden_trips;
        let mut work = Vec::new();
        work.resize_with(pool.threads(), Mutex::default);
        Scratch {
            pool,
            starts: Starts::default(),
            reach: None,
            bounds: Bounds::default(),
            arrived: vec![0; table.station_count.div_ceil(64)],
            states: TripStates::new(trips),
            rides: Vec::new(),
            last: LastRides::new(trips),
            touched: vec![0; trips.div_ceil(64)],
            paths: Vec::new(),
            work,
            boardings: vec![Boardings::default()],
        }
    }

    /// The station's path, if the last search found one with at most so many changes.
    pub fn path(&self, station: usize, max_transfers: usize) -> Option<Path> {
        Some(self.paths[station]).filter(|path| path.ride != NO_RIDE && usize::from(path.transfers) <= max_transfers)
    }

    /// The path's rides from the last one back, each with the place in the arrivals where it is left.
    pub fn rides_back(&self, path: Path) -> impl Iterator<Item = (Ride, u32)> {
        let mut next = (path.ride, path.arrival);
        std::iter::from_fn(move || {
            let (ride, left_at) = next;
            let ride = *self.rides.get(ride as usize)?;
            next = (ride.previous, ride.left_at);
            Some((ride, left_at))
        })
    }

    /// The stations' rows, as the server's and the browser's interfaces hand them out, seven numbers each: station,
    /// transfers, minutes, 1 if its path is only estimated, and how often there is one like it ([`Frequency`]): days,
    /// departures, and the days these are out of.
    pub fn rows(&self, table: &Timetable, stations: &[u32]) -> Vec<u32> {
        stations.iter().flat_map(|&station| {
            let path = self.paths[station as usize];
            let Frequency { days, covered_days, departures } = path.frequency;
            [station, u32::from(path.transfers), u32::from(path.minutes), u32::from(self.is_estimated(table, path)),
             u32::from(days), u32::from(departures), u32::from(covered_days)]
        }).collect()
    }

    /// After the last round: gives back what only the rounds needed, for the next search to find its way in.
    pub fn finish(&mut self) {
        if GIVES_BACK {
            self.last.give_back();
            self.states.give_back();
        }
    }

    pub fn is_estimated(&self, table: &Timetable, path: Path) -> bool {
        self.rides_back(path).any(|(ride, _)| {
            table.is_estimated(trip_of(table.departures.place(ride.departure as usize)))
        })
    }
}

pub struct Search<'a> {
    pub table: &'a Timetable,
    pub scratch: &'a mut Scratch,
    pub query: Query,
    pub round: usize,
}

/// A search between its rounds, for callers that do something with each.
pub struct Rounds {
    query: Query,
    next: usize,
    // The first round is of a search without changes: the whole one has to know every change before its first minutes
    direct_first: bool,
}

// From so many changes on, a search without any, under 1 ms, shows the first stations sooner
const DIRECT_FIRST_FROM_TRANSFERS: usize = 2;

impl Rounds {
    pub fn new(query: Query) -> Rounds {
        let direct_first = query.finds_wanted_first() && query.max_transfers >= DIRECT_FIRST_FROM_TRANSFERS;
        Rounds { query, next: 0, direct_first }
    }

    pub fn has_next(&self, scratch: &Scratch) -> bool {
        match self.next {
            0 => true,
            1 if self.direct_first => true,
            round => round <= self.query.max_transfers && scratch.last.count() > 0,
        }
    }

    /// Runs the next round, always on the same timetable and scratch; answers the stations it found a path to, in
    /// order, or None if none was left.
    pub fn next(&mut self, table: &Timetable, scratch: &mut Scratch) -> Option<Vec<u32>> {
        if !self.has_next(scratch) {
            scratch.finish();
            return None;
        }
        let mut search = match self.next {
            0 if self.direct_first => Search::start(table, scratch, Query { max_transfers: 0, ..self.query }),
            0 => Search::start(table, scratch, self.query),
            1 if self.direct_first => {
                // The whole search goes over the direct one's round again
                let mut search = Search::start(table, scratch, self.query);
                search.next_round();
                search
            }
            round => Search { table, scratch, query: self.query, round },
        };
        let found = if search.has_next_round() { search.next_round() } else { Vec::new() };
        if self.next == 0 && self.direct_first {
            search.scratch.finish();
        }
        self.next += 1;
        Some(found)
    }
}

impl<'a> Search<'a> {
    pub fn start(table: &'a Timetable, scratch: &'a mut Scratch, query: Query) -> Search<'a> {
        let limits = Limits {
            min_wait: query.min_wait_minutes * SECONDS_PER_MINUTE,
            max_wait: query.max_wait_minutes * SECONDS_PER_MINUTE,
        };
        if GIVES_BACK {
            scratch.rides = Vec::new();
        }
        scratch.rides.clear();
        scratch.starts = table.starts(query.start);
        let mut search = Search { table, scratch, query, round: 0 };
        match query.max_journey_minutes {
            Some(limit) => {
                let Scratch { bounds, starts, .. } = &mut *search.scratch;
                bounds.start(table, starts, query.min_wait_minutes, limit, query.max_transfers);
            }
            None => search.find_wanted(&limits),
        }
        let scratch = &mut *search.scratch;
        scratch.states.start_search();
        scratch.last.forget();
        scratch.paths.clear();
        scratch.paths.resize(table.station_count, NO_PATH);
        for work in &mut scratch.work {
            let work = unpoisoned(work);
            work.boarder.start_search(&limits, table.day_moves);
            work.chooser.start_search();
        }
        search
    }

    fn find_wanted(&mut self, limits: &Limits) {
        let table = self.table;
        let Scratch { pool, starts, reach, .. } = &mut *self.scratch;
        let reach = reach.get_or_insert_with(|| Reach::new(table, pool));
        reach.run(table, pool, starts, limits, self.query.max_transfers);
        reach.keep_wanted(table, pool, starts, limits);
        if GIVES_BACK {
            reach.give_back();
        }
    }

    pub fn has_next_round(&self) -> bool {
        self.round == 0 || self.round <= self.query.max_transfers && self.scratch.last.count() > 0
    }

    /// Runs the next round; answers the stations it found a path to, in order.
    pub fn next_round(&mut self) -> Vec<u32> {
        self.scratch.boardings.iter_mut().for_each(Boardings::clear);
        let found =
            if self.query.finds_wanted_first() { self.next_wanted_round() } else { self.next_round_within() };
        self.round += 1;
        found
    }

    fn next_wanted_round(&mut self) -> Vec<u32> {
        let reach = self.scratch.reach.as_ref().expect("a first pass");
        let few = self.scratch.pool.threads() == 1 || self.round == 0
            || reach.round_cuts(self.round).iter().map(|cut| cut.catches.len()).sum::<usize>() < FEW_CATCHES;
        if self.round == 0 {
            let departures = reach.first_departures.clone();
            self.board_first(departures.into_iter());
        } else if few {
            self.board_and_ride_wanted();
        } else {
            self.board_wanted();
        }
        self.ride_lists(few, true);
        self.find_wanted_paths()
    }

    /// Boards the first ride's departures, all from the starts.
    pub fn board_first(&mut self, positions: impl Iterator<Item = u32>) {
        let table = self.table;
        self.scratch.boardings[0].all.extend(positions.map(|position| {
            let place = table.departures.place(position as usize);
            let start = i16::try_from(table.departure_minute(position as usize)).expect("a timetable's minute");
            Boarding {
                ride: Ride { departure: position, previous: NO_RIDE, left_at: 0, start },
                place,
                days: table.first_days(trip_of(place)),
            }
        }));
    }

    /// Finds the round's boardings and rides them, a cut of its stations after the other.
    fn board_and_ride_wanted(&mut self) {
        let table = self.table;
        let cuts = self.scratch.reach.as_ref().expect("a first pass").round_cuts(self.round).len();
        for cut in 0..cuts {
            let Scratch { starts, reach, states, rides, last, work, boardings, .. } = &mut *self.scratch;
            let round = self.query.round(table, starts, last, rides, Some(states));
            let work = unpoisoned(&mut work[0]);
            let cuts = reach.as_ref().expect("a first pass").round_cuts(self.round);
            cuts[cut].for_each_wanted(table, |catches, awaited| {
                work.boarder.board_wanted(&round, catches, awaited, &mut boardings[0].all);
            });
            self.ride_first_list();
        }
    }

    /// Finds the round's boardings, a cut of its stations at a time, each into its own list.
    fn board_wanted(&mut self) {
        let table = self.table;
        let Scratch { pool, starts, reach, rides, last, work, boardings, .. } = &mut *self.scratch;
        let cuts = reach.as_ref().expect("a first pass").round_cuts(self.round);
        let round = self.query.round(table, starts, last, rides, None);
        board_cuts(pool, work, boardings, cuts, |boarder, cut, boardings| {
            cut.for_each_wanted(table, |catches, awaited| boarder.board_wanted(&round, catches, awaited, boardings));
        });
    }

    /// Rides the first list's boardings, on this thread.
    pub fn ride_first_list(&mut self) {
        let Scratch { states, rides, last, touched, boardings, .. } = &mut *self.scratch;
        for boarding in boardings[0].all.drain(..) {
            let trip = trip_of(boarding.place);
            let touched = &mut touched[trip / PART_TRIPS * PART_WORDS..];
            let number = rides.len() as u32;
            let mut states = states.part_of(trip);
            if last.part_of(trip).ride(&mut states, &boarding, &self.table.stop_count, number, touched) {
                make_room(rides);
                rides.push(boarding.ride);
            }
        }
    }

    /// Rides the lists' boardings, in order, some trips on each thread; then ends the round if there are no more.
    pub fn ride_lists(&mut self, few: bool, ends: bool) {
        let (table, settles) = (self.table, self.query.finds_wanted_first());
        let Scratch { pool, states, rides, last, touched, boardings, .. } = &mut *self.scratch;
        // In one step, as doubling would leave room unused
        let more: usize = boardings.iter().map(|boardings| boardings.all.len()).sum();
        if rides.capacity() - rides.len() < more {
            rides.reserve_exact(more.max(rides.len() / 2));
        }
        let mut numbers = Vec::new();
        for boardings in &*boardings {
            numbers.push(rides.len() as u32);
            rides.extend(boardings.all.iter().map(|boarding| boarding.ride));
        }
        assert!(rides.len() <= MAX_RIDES, "Too many rides");
        let lanes = if few { 1 } else { pool.lanes() };
        let parts = states.parts().zip(last.parts()).zip(touched.chunks_mut(PART_WORDS)).enumerate();
        let parts = into_lanes(lanes, parts.map(|(part, ((states, last), touched))| (part, states, last, touched)));
        let boardings = &*boardings;
        pool.for_each(few, parts.into_iter().enumerate(), |_, (lane, mut parts)| {
            let mut ride = |boarding: &Boarding, number: u32| {
                let (_, states, last, touched) = &mut parts[trip_of(boarding.place) / PART_TRIPS / lanes];
                last.rides.ride(states, boarding, &table.stop_count, number, touched);
            };
            for (boardings, &first) in boardings.iter().zip(&numbers) {
                if few {
                    boardings.all.iter().zip(first..).for_each(|(boarding, number)| ride(boarding, number));
                } else if !boardings.all.is_empty() {
                    boardings.of_lane(lane).for_each(|(index, boarding)| ride(boarding, first + index));
                }
            }
            for (part, states, last, touched) in parts.iter_mut().filter(|_| ends) {
                last.end_round(states, *part * PART_TRIPS, touched, settles);
            }
        });
    }

    /// Gives the stations the first pass found in this round their path.
    fn find_wanted_paths(&mut self) -> Vec<u32> {
        let Scratch { starts, reach, .. } = &*self.scratch;
        let found = reach.as_ref().expect("a first pass").found_in(self.round);
        let stations: Vec<u32> =
            found.filter(|&station| !starts.contains(station)).map(|station| station as u32).collect();
        self.find_paths(&stations)
    }

    /// Gives each of the stations the round's rides reach the path with the one of them that runs regularly; answers
    /// those that got one.
    pub fn find_paths(&mut self, stations: &[u32]) -> Vec<u32> {
        let (table, transfers) = (self.table, self.round as u8);
        let arrivals: usize = stations.iter().map(|&station| table.arrivals.range(station as usize).len()).sum();
        let Scratch { pool, starts, rides, last, paths, work, .. } = &mut *self.scratch;
        let round = self.query.round(table, starts, last, rides, None);
        let mut chosen = vec![NO_PATH; stations.len()];
        let items = stations.chunks(STATIONS_AT_ONCE).zip(chosen.chunks_mut(STATIONS_AT_ONCE));
        pool.for_each(arrivals < FEW_ARRIVALS, items, |thread, (stations, paths)| {
            let mut work = lock(&work[thread]);
            for (&station, path) in stations.iter().zip(paths) {
                if let Some((minutes, arrival)) = work.chooser.choose_ride(&round, station as usize) {
                    let frequency = work.chooser.frequency(&round, &arrival);
                    *path = Path {
                        ride: arrival.ride,
                        arrival: arrival.position,
                        minutes: minutes as u16,
                        transfers,
                        frequency,
                    };
                }
            }
        });
        let mut found = Vec::new();
        for (&station, path) in stations.iter().zip(chosen).filter(|(_, path)| path.ride != NO_RIDE) {
            paths[station as usize] = path;
            found.push(station);
        }
        found
    }
}

/// Boards the cuts on all threads, each into its own list, sorted by the lanes the trips are ridden in.
pub fn board_cuts<C: Sync>(pool: &mut Pool, work: &[Mutex<Work>], boardings: &mut Vec<Boardings>, cuts: &[C],
                           board: impl Fn(&mut Boarder, &C, &mut Vec<Boarding>) + Sync) {
    if boardings.len() < cuts.len() {
        boardings.resize_with(cuts.len(), Boardings::default);
    }
    let lanes = pool.lanes();
    pool.for_each(false, cuts.iter().zip(boardings), |thread, (cut, boardings)| {
        board(&mut lock(&work[thread]).boarder, cut, &mut boardings.all);
        boardings.sort_lanes(lanes);
    });
}

impl Query {
    /// Whether a search first finds what its rounds need, by days alone: its first minutes come after all of that.
    pub fn finds_wanted_first(&self) -> bool {
        self.max_journey_minutes.is_none()
    }

    /// What a round reads while it looks at stations.
    pub fn round<'b>(&self, table: &'b Timetable, starts: &'b Starts, last: &'b LastRides, rides: &'b [Ride],
                     reached: Option<&'b TripStates>) -> Round<'b> {
        Round {
            table,
            starts,
            last,
            rides,
            min_wait: self.min_wait_minutes * SECONDS_PER_MINUTE,
            most_minutes: self.max_journey_minutes.unwrap_or(i32::MAX),
            reached,
        }
    }
}
