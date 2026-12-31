//! The first pass of a search, days only: in which round each stop of each trip is reached first on each day. Whatever
//! follows from there depends on the stop and the day alone, so every station's path with the fewest changes lies in
//! these layers, and the passes after this one look at nothing else. For searches without a journey limit.
//!
//! A round has two steps, each spread over the search's threads: stations look only at what the rounds before settled
//! and list the departures they catch; then the trips take those, in order, and settle what the round reached.

mod leads;
mod ride;
mod trip_days;
mod turn;
mod wanted;

use std::sync::Mutex;
use std::sync::atomic::{AtomicU8, AtomicU64, Ordering::Relaxed};

use super::common::{PART_TRIPS, bits_of};
use super::lists::trip_of;
use super::pool::{Pool, lock};
use super::starts::Starts;
use super::timetable::Timetable;
use leads::Leading;
use ride::{ByLane, NO_PIECE, Part, Piece};
use trip_days::TripDays;
use turn::{LeadsOn, Round, Turn};

// In how many rounds before the last one to look whether a departure leads on: more cost more than they save
const LIMITED_ROUNDS: usize = 2;
// After fewer in the last round, a round takes less time than finding which departures lead on
const MANY_TRIPS: usize = if cfg!(test) { 3 } else { 5_000 };
// Before it, too little is settled for looking at the clock to pay
const FIRST_ROUND_BY_TIME: usize = 3;
// From it on so few stations are not found yet that going back from them pays however many rides are left
const LATE_ROUND: usize = 6;

// Less than this isn't worth waking a thread for: departures and arrivals of the stations, trips with rides
const FEW_EVENTS: usize = if cfg!(test) { 20 } else { 40_000 };
const FEW_TRIPS: usize = if cfg!(test) { 3 } else { 2_000 };
// About how many departures and arrivals the stations of a cut have
const EVENTS_PER_CUT: usize = if cfg!(test) { 16 } else { 1 << 15 };

pub const NOT_FOUND: u8 = u8::MAX;

/// Which catches of a round to list.
#[derive(Clone, Copy)]
enum Pass {
    All,
    // Those that lead directly to a station not found, of the stations one ride from one only if they are told apart by
    // now; `only` if no second pass follows
    Direct { near_only: bool, only: bool },
    // Those the first pass left out that lead on
    Rest,
}

/// A departure that arrivals of the round before catch on these days, new at its next stop.
// Packed: 12 bytes instead of 16, which saves some MB of the browser's memory
#[derive(Clone, Copy)]
#[repr(C, packed(4))]
pub struct Catch {
    pub position: u32,
    pub days: u64,
}

/// How long the search may wait at each change, in seconds.
pub struct Limits {
    pub min_wait: i32,
    pub max_wait: i32,
}

/// What some stations in a row catch in a round, by departure.
#[derive(Default)]
pub struct Cut {
    pub catches: Vec<Catch>,
    // Where the arrivals are they are boarded from, after [`Reach::keep_wanted`]
    arrivals: Vec<u32>,
}

/// The last round's trips.
struct LastTrips {
    // Per trip its first piece, for most the only one
    first: Vec<Piece>,
    // Bits: those that have any
    has: Vec<u64>,
}

pub struct Reach {
    days: TripDays,
    parts: Vec<Part>,
    last: LastTrips,
    // Bits: trips ridden in this round
    touched: Vec<u64>,
    cuts: Vec<Cut>,
    // The round's cuts by lane, when it has more than one
    by_lane: Vec<ByLane>,
    // Where each round's cuts start, one more for the end
    round_cuts: Vec<usize>,
    // Per station the round that found it
    found_in: Vec<AtomicU8>,
    // Bits: stations the last round arrived at, one list per lane
    arrived: Vec<Vec<u64>>,
    departure_open: Vec<AtomicU64>,
    turns: Vec<Mutex<Turn>>,
    leading: Leading,
    // Per trip the last stop the passes after this one need, in one round and in the one before
    wanted_until: Vec<AtomicU8>,
    wanted_before: Vec<AtomicU8>,
    // The departures of round 0 they need
    pub first_departures: Vec<u32>,
}

/// Raises the value to at least this one, whatever other threads do.
fn raise(value: &AtomicU8, to: u8) {
    if value.load(Relaxed) < to {
        value.fetch_max(to, Relaxed);
    }
}

fn zeros(count: usize) -> Vec<AtomicU8> {
    (0..count).map(|_| AtomicU8::new(0)).collect()
}

/// Adds other departures' catches, both in order.
fn merge(catches: &mut Vec<Catch>, more: &[Catch]) {
    let (mut own, mut others) = (catches.len(), more.len());
    catches.reserve_exact(others);
    catches.extend_from_slice(more);
    if own == 0 {
        return;
    }
    // From the end on, so that nothing is overwritten that is still to move
    while own > 0 && others > 0 {
        let takes_own = catches[own - 1].position > more[others - 1].position;
        catches[own + others - 1] = if takes_own { catches[own - 1] } else { more[others - 1] };
        own -= usize::from(takes_own);
        others -= usize::from(!takes_own);
    }
    catches[..others].copy_from_slice(&more[..others]);
}

impl Reach {
    pub fn new(table: &Timetable, pool: &Pool) -> Reach {
        let threads = pool.threads();
        let trips = table.ridden_trips;
        let mut reach = Reach {
            days: TripDays::new(table),
            parts: Vec::new(),
            last: LastTrips { first: Vec::new(), has: vec![0; trips.div_ceil(64)] },
            touched: vec![0; trips.div_ceil(64)],
            cuts: Vec::new(),
            by_lane: Vec::new(),
            round_cuts: Vec::new(),
            found_in: zeros(table.station_count),
            arrived: Vec::new(),
            departure_open: (0..table.departures.len().div_ceil(64)).map(|_| AtomicU64::new(0)).collect(),
            turns: Vec::new(),
            leading: Leading::default(),
            wanted_until: zeros(trips),
            wanted_before: zeros(trips),
            first_departures: Vec::new(),
        };
        reach.parts.resize_with(trips.div_ceil(PART_TRIPS), Part::default);
        reach.arrived.resize_with(if threads == 1 { 1 } else { pool.lanes() }, || {
            vec![0; table.station_count.div_ceil(64)]
        });
        reach.turns.resize_with(threads, Mutex::default);
        reach
    }

    pub fn run(&mut self, table: &Timetable, pool: &mut Pool, starts: &Starts, limits: &Limits, max_transfers: usize) {
        self.days.start_search(table);
        self.last.first.resize(table.ridden_trips, NO_PIECE);
        self.leading.limited = false;
        for part in &mut self.parts {
            part.pieces.clear();
            part.rows.clear();
            part.row_start.clear();
        }
        self.round_cuts.clear();
        self.round_cuts.push(0);
        self.found_in.iter_mut().for_each(|round| *round.get_mut() = NOT_FOUND);
        starts.stations().for_each(|start| *self.found_in[start].get_mut() = 0);
        self.departure_open.iter_mut().for_each(|open| *open.get_mut() = u64::MAX);
        for round in 0..=max_transfers {
            let lanes = if round == 0 {
                let cut = self.add_cuts(1);
                self.cuts[cut].catches.extend(table.first_departures(starts).map(|position| {
                    let days = table.first_days(trip_of(table.departures.place(position)));
                    Catch { position: position as u32, days }
                }));
                1
            } else {
                self.catch_round(table, pool, starts, limits, round, max_transfers - round)
            };
            self.ride_and_settle(table, pool, starts, round, lanes);
            // Nothing can be caught from nothing
            if self.parts.iter().all(|part| part.rows_of_last().is_empty()) {
                break;
            }
        }
    }

    /// Lists what the stations catch in a round after the first one; answers in how many lanes to ride it. A late round
    /// after many trips only looks at the departures that lead on, twice: first at those that lead directly to a
    /// station not found, which tells what the round finds, then at those that lead on to what is still not found after
    /// it.
    fn catch_round(&mut self, table: &Timetable, pool: &mut Pool, starts: &Starts, limits: &Limits, round: usize,
                   rides_after: usize) -> usize {
        let limited_before = self.leading.limited;
        if !limited_before {
            let trips: usize = self.parts.iter().map(|part| part.rows_of_last().len()).sum();
            self.leading.limited = (rides_after <= LIMITED_ROUNDS || round >= LATE_ROUND) && trips >= MANY_TRIPS;
            if !self.leading.limited {
                return self.board_stations(table, pool, limits, round, Pass::All);
            }
            self.count_rides_to(table, pool, starts, 0);
            self.find_useful(table, pool, 0);
            std::mem::swap(&mut self.leading.useful_until, &mut self.leading.direct_until);
        }
        // A ride more from the stations that are not found or lead to one, as counted in the round before
        let direct = Pass::Direct { near_only: limited_before, only: rides_after == 0 };
        let lanes = self.board_stations(table, pool, limits, round, direct);
        if rides_after == 0 {
            return lanes;
        }
        self.find_stations(table, pool, round);
        self.count_rides_to(table, pool, starts, rides_after);
        self.find_useful(table, pool, 0);
        self.leading.next_direct_until.clone_from(&self.leading.useful_until);
        if round >= FIRST_ROUND_BY_TIME {
            self.go_back_by_time(table, pool, limits, rides_after);
        } else {
            self.find_useful(table, pool, rides_after);
        }
        let lanes = self.board_stations(table, pool, limits, round, Pass::Rest);
        std::mem::swap(&mut self.leading.direct_until, &mut self.leading.next_direct_until);
        lanes
    }

    /// Empty cuts for the round; answers the first.
    fn add_cuts(&mut self, count: usize) -> usize {
        let first = *self.round_cuts.last().expect("a round's start");
        let end = first + count;
        if self.cuts.len() < end {
            self.cuts.resize_with(end, Cut::default);
        }
        self.cuts[first..end].iter_mut().for_each(|cut| {
            cut.catches.clear();
            cut.arrivals.clear();
        });
        self.round_cuts.push(end);
        first
    }

    /// What the stations caught in the round, by departure; after [`Reach::keep_wanted`] only what is wanted of it.
    pub fn round_cuts(&self, round: usize) -> &[Cut] {
        &self.cuts[self.round_cuts[round]..self.round_cuts[round + 1]]
    }

    /// The stations the round found, in order.
    pub fn found_in(&self, round: usize) -> impl Iterator<Item = usize> {
        (0..self.found_in.len()).filter(move |&station| usize::from(self.found_in[station].load(Relaxed)) == round)
    }

    /// Lets every station the last round arrived at list its catches, or add those it left out the first time; answers
    /// in how many lanes to ride them.
    fn board_stations(&mut self, table: &Timetable, pool: &mut Pool, limits: &Limits, round: usize, pass: Pass)
                      -> usize {
        let again = matches!(pass, Pass::Rest);
        // The catches of a first of two passes are not ridden before the second adds to them
        let sorts = !matches!(pass, Pass::Direct { only: false, .. });
        let most_rides = matches!(pass, Pass::Direct { near_only: true, .. }).then_some(1);
        let (all, others) = self.arrived.split_first_mut().expect("a lane");
        for lane in others {
            all.iter_mut().zip(lane).for_each(|(all, arrived)| *all |= *arrived);
        }
        // The stations, each with the events of those before it
        let mut events = 0;
        let mut stations = Vec::new();
        for station in all.iter().enumerate().flat_map(|(word, &bits)| bits_of(word, bits)) {
            stations.push((station as u32, events));
            events += table.departures.range(station).len() + table.arrivals.range(station).len();
        }
        let few = events < FEW_EVENTS || pool.threads() == 1;
        let cuts = events.div_ceil(EVENTS_PER_CUT).max(1);
        let lanes = if few { 1 } else { self.arrived.len() };
        if self.by_lane.len() < cuts {
            self.by_lane.resize_with(cuts, ByLane::default);
        }
        let first = if again { self.round_cuts[round] } else { self.add_cuts(cuts) };
        let leading = &self.leading;
        let view = Round {
            table,
            limits,
            days: &self.days,
            parts: &self.parts,
            last: &self.last,
            last_round: round - 1,
            departure_open: &self.departure_open,
            leads_on: LeadsOn {
                useful_until: leading.limited
                    .then_some(if again { &leading.useful_until } else { &leading.direct_until }),
                useful_days: (again && round >= FIRST_ROUND_BY_TIME).then_some(&leading.useful_days),
                looked_at_until: again.then_some(&leading.direct_until),
            },
        };
        let start_of = |cut: usize| stations.partition_point(|&(_, before)| before < events * cut / cuts);
        let turns = &self.turns;
        let leads_on = |station: u32| {
            most_rides.is_none_or(|most| usize::from(leading.rides_to[station as usize].load(Relaxed)) <= most)
        };
        let items = self.cuts[first..first + cuts].iter_mut().zip(&mut self.by_lane).enumerate();
        pool.for_each(few, items, |thread, (index, (cut, by_lane))| {
            let mut turn = lock(&turns[thread]);
            let end = if index + 1 == cuts { stations.len() } else { start_of(index + 1) };
            // Gathered in room that stays, so that a cut's own memory is no larger than its catches
            let mut catches = std::mem::take(&mut turn.catches);
            for &(station, _) in stations[start_of(index)..end].iter().filter(|&&(station, _)| leads_on(station)) {
                turn.board_station(&view, station as usize, &mut catches);
            }
            merge(&mut cut.catches, &catches);
            catches.clear();
            turn.catches = catches;
            if sorts && lanes > 1 {
                by_lane.sort(&cut.catches, table, lanes);
            }
        });
        lanes
    }

    /// After [`Self::keep_wanted`]: frees what the rounds' minutes don't read.
    pub fn give_back(&mut self) {
        for cut in &mut self.cuts {
            cut.catches.shrink_to_fit();
            cut.arrivals.shrink_to_fit();
        }
        for part in &mut self.parts {
            (part.pieces, part.rows) = (Vec::new(), Vec::new());
        }
        self.by_lane = Vec::new();
        self.leading = Leading::default();
        self.last.first = Vec::new();
        self.days.give_back();
    }
}
