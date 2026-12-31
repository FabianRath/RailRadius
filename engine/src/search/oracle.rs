//! The search checked against one too simple to be wrong ([`reaching`]), on random small timetables: each station it can
//! reach is found with the fewest changes there are, within a journey limit and without, and each path is a journey
//! that runs. Where they differ, the timetable is cut down to the smallest that still differs and printed.
//!
//! Which of a station's journeys is shown (B26) it checks only where no change is needed ([`direct`]); after a change
//! only that it is at most half an hour slower than the fastest.

use super::build::build;
use super::choice::{MAX_SLOWER_MINUTES, MIN_DAY_SHARE_DIVISOR};
use super::columns::{Columns, ColumnsSource};
use super::frequency::{Frequency, GOES_ON_DIVISOR, SAME_DEPARTURE_MINUTES, most_minutes};
use super::lists::trip_of;
use super::odd::Whole;
use super::random::Random;
use super::search::{Path, Query, Rounds, Scratch};
use super::tests::{STOPS_PER_TRIP, TODAY as LARGE_TODAY, columns, long_columns, run};
use super::timetable::Timetable as Table;
use crate::days::{DAYS_PER_WEEK, HORIZON_DAYS, Horizon, Mode, PAST_DAYS, ServiceDays};
use crate::result::ResultColumns;
use crate::time::{NO_LEG, clock_change_days};
use std::collections::{BTreeMap, BTreeSet};
use std::hash::{DefaultHasher, Hash, Hasher};

const TODAY: i32 = 20_000;
const MAX_TRANSFERS: usize = 10;
const DAY: i64 = 86_400;

#[derive(Clone, Debug)]
struct Stop {
    station: usize,
    arrival: i32,
    departure: i32,
    /// Its departure time runs on enough days to ride on (`RareTrainFilter`)
    regular: bool,
    /// Whether passengers may get on and off there
    may_board: bool,
    may_alight: bool,
    /// Whether a change onto its departure takes the station's check-in
    check_in: bool,
}

/// A train with the epoch days it runs on; None for a feed without calendar, whose trains run every day.
#[derive(Clone, Debug)]
struct Train {
    stops: Vec<Stop>,
    days: Option<Vec<i32>>,
    // The trip's quality byte: 0 exact, 1 estimated, 0b100 only in the theoretical network, 0b1000 and 0b10000 the two
    // other phases of the clocks
    quality: u8,
}

impl Train {
    fn runs_on(&self, day: i32) -> bool {
        self.days.as_ref().is_none_or(|days| days.contains(&day))
    }

    /// Whether it runs on that day or any after it.
    fn runs_from(&self, day: i32) -> bool {
        self.days.as_ref().is_none_or(|days| days.iter().any(|&runs| runs >= day))
    }

    /// How many days before today it can have set off on and still be caught today: one per midnight it passes.
    fn past_days(&self) -> i32 {
        let last = self.stops.iter().map(|stop| stop.departure).max().unwrap();
        (last / DAY as i32).clamp(0, PAST_DAYS)
    }
}

#[derive(Clone, Debug)]
struct Timetable {
    stations: usize,
    trains: Vec<Train>,
    // Of a city if there are several
    starts: Vec<usize>,
    min_wait_minutes: i32,
    max_wait_minutes: i32,
    mode: Mode,
    horizon: Horizon,
    // The first day a journey can begin on
    today: i32,
    // Whether the source says which trips have every time, as browser files do
    whole: bool,
    // How many days from today on the reference looks at journeys of: after them all repeats
    reference_days: i32,
    // Per station the least minutes of a change there, and of one onto its departures with check-in; empty for none
    change_minutes: Vec<u8>,
    check_in_minutes: Vec<u8>,
    // The first train of each feed and the epoch day its timetable ends on
    feed_ends: Vec<(usize, i32)>,
}

impl Timetable {
    /// How many days from today on the timetable of the train's feed covers.
    fn covered_days(&self, train: usize) -> i32 {
        let end = self.feed_ends.iter().rev().find(|&&(first, _)| first <= train);
        end.map_or(i32::MAX, |&(_, day)| day - self.today + 1)
    }

    /// The least minutes a change onto the departure from the stop takes: the search's, or its station's.
    fn least_wait(&self, stop: &Stop) -> i32 {
        let of = |minutes: &[u8]| i32::from(minutes.get(stop.station).copied().unwrap_or(0));
        let check_in = if stop.check_in { of(&self.check_in_minutes) } else { 0 };
        self.min_wait_minutes.max(of(&self.change_minutes)).max(check_in)
    }

    /// Whether a search in its mode rides the train.
    fn rides(&self, train: &Train) -> bool {
        self.mode == Mode::Theoretical || train.quality & 0b100 == 0
    }

    /// The days a journey can begin on.
    fn first_days(&self) -> std::ops::Range<i32> {
        self.today..self.today + self.reference_days
    }

    /// The days on which a journey can ride the train: also before today, if it runs past midnight (#445).
    fn days_of(&self, train: &Train) -> std::ops::Range<i32> {
        self.today - train.past_days()..self.first_days().end
    }

    fn table(&self, horizon: Horizon, columns: &Columns) -> Table {
        let source = ColumnsSource::new(columns);
        let table = if self.whole {
            build(&Whole(source, columns), self.today, self.mode, horizon)
        } else {
            build(&source, self.today, self.mode, horizon)
        };
        table.unwrap()
    }

    /// A search from its starts with its waits.
    fn query(&self, max_transfers: usize, max_journey_minutes: Option<i32>) -> Query {
        let &Timetable { min_wait_minutes, max_wait_minutes, .. } = self;
        // The only city comes after the stations
        let start = if let [start] = self.starts[..] { start } else { self.stations };
        Query { start, min_wait_minutes, max_wait_minutes, max_transfers, max_journey_minutes }
    }

    fn columns(&self) -> Columns {
        let first_word = self.today / 64;
        let patterns = self.trains.iter().map(|train| match &train.days {
            None => ServiceDays::every_day(),
            Some(days) => {
                let last = days.iter().max().map_or(0, |day| day / 64 - first_word);
                let mut words = vec![0; 3.max(last as usize + 1)];
                for day in days.iter().filter(|&&day| day / 64 >= first_word) {
                    words[(day / 64 - first_word) as usize] |= 1 << (day % 64);
                }
                ServiceDays::new(first_word, words)
            }
        });
        let stops = || self.trains.iter().flat_map(|train| &train.stops);
        let mut trip_first_event = vec![0];
        for train in &self.trains {
            trip_first_event.push(trip_first_event.last().unwrap() + train.stops.len() as i32);
        }
        let bits = |holds: fn(&Stop) -> bool| {
            let mut words = vec![0u64; stops().count().div_ceil(64)];
            for (event, _) in stops().enumerate().filter(|(_, stop)| holds(stop)) {
                words[event / 64] |= 1 << (event % 64);
            }
            words
        };
        Columns {
            station_count: self.stations,
            trip_first_event,
            ev_station: stops().map(|stop| stop.station as i32).collect(),
            ev_dep_sec: stops().map(|stop| stop.departure).collect(),
            ev_arr_sec: stops().map(|stop| stop.arrival).collect(),
            no_boarding: bits(|stop| !stop.may_board),
            no_alighting: bits(|stop| !stop.may_alight),
            day_patterns: patterns.collect(),
            trip_day_pattern: (0..self.trains.len() as i32).collect(),
            trip_quality: self.trains.iter().map(|train| train.quality).collect(),
            regular_departure: bits(|stop| stop.regular),
            change_minutes: self.change_minutes.clone(),
            check_in_minutes: self.check_in_minutes.clone(),
            check_in: bits(|stop| stop.check_in),
            city_start: vec![0, self.starts.len() as i32],
            city_stations: self.starts.iter().map(|&station| station as i32).collect(),
            feed_first_trip: self.feed_ends.iter().map(|&(train, _)| train as i32).collect(),
            feed_last_day: self.feed_ends.iter().map(|&(_, day)| day).collect(),
        }
    }
}

/// The minutes between two times as a clock without seconds shows them.
fn clock_minutes(from: i64, to: i64) -> i64 {
    to.div_euclid(60) - from.div_euclid(60)
}

/// What a leg or a dwell adds to a journey's minutes: the clock's, a day more if it falls over an hour back, as a train
/// does that runs past midnight without its times counting on, and none if it falls less far back.
fn running(from: i32, to: i32) -> i64 {
    let minutes = clock_minutes(i64::from(from), i64::from(to));
    if minutes < -60 { minutes + DAY / 60 } else { minutes.max(0) }
}

/// The running minutes from boarding at one stop to leaving at a later one; None if a ride can't go all that way.
fn ride_minutes(stops: &[Stop], board: usize, alight: usize) -> Option<i64> {
    if stops[board..alight].iter().any(|stop| stop.departure == NO_LEG || !stop.regular) {
        return None;
    }
    let legs: i64 = (board..alight).map(|stop| running(stops[stop].departure, stops[stop + 1].arrival)).sum();
    Some(legs + (board + 1..alight).map(|stop| running(stops[stop].arrival, stops[stop].departure)).sum::<i64>())
}

/// A departure from a start: the train's service day, the minute on it, and the station.
type Start = (i32, i32, usize);

/// The fewest minutes of a journey, and the first and last start of those that take them.
#[derive(Clone, Copy)]
struct Fewest {
    minutes: i64,
    starts: (Start, Start),
}

impl Fewest {
    fn and(self, other: Option<Fewest>) -> Fewest {
        let Some(other) = other.filter(|other| other.minutes <= self.minutes) else { return self };
        if other.minutes < self.minutes {
            return other;
        }
        let ((first, last), (other_first, other_last)) = (self.starts, other.starts);
        Fewest { starts: (first.min(other_first), last.max(other_last)), ..self }
    }

    fn after(self, minutes: i64) -> Fewest {
        Fewest { minutes: self.minutes + minutes, ..self }
    }
}

/// Where a train of one date is: per stop the fastest journeys that are on board when it arrives there.
struct Run {
    train: usize,
    day: i32,
    fewest: Vec<Option<Fewest>>,
}

/// What reaches a station: the fastest journeys with each train of one date.
type Reaching = Vec<Fewest>;

/// Whether the clocks change between the two service days, so that they are not 24 hours apart for each day between.
fn over_clock_change(day: i32, other: i32) -> bool {
    clock_change_days(day.min(other) + 1..day.max(other) + 1).next().is_some()
}

/// Per number of changes and station, what reaches it with at most that many changes. A change is made to whichever
/// train leaves within the wait, whatever service days the trains run on, but never to the run one is on, nor over a
/// night in which the clocks change.
fn reaching(timetable: &Timetable, max_changes: usize) -> Vec<Vec<Reaching>> {
    let trains = &timetable.trains;
    let mut runs: Vec<Run> = Vec::new();
    for (train, _) in trains.iter().enumerate().filter(|(_, train)| timetable.rides(train)) {
        // Like the search, no ride of a service day beyond those a journey can begin on
        for day in timetable.days_of(&trains[train]).filter(|&day| trains[train].runs_on(day)) {
            runs.push(Run { train, day, fewest: vec![None; trains[train].stops.len()] });
        }
    }
    let at = |run: &Run, seconds: i32| i64::from(run.day) * DAY + i64::from(seconds);
    // Per station the trains that can be boarded there
    let mut boardings: Vec<Vec<(usize, usize)>> = vec![Vec::new(); timetable.stations];
    for (index, run) in runs.iter().enumerate() {
        for (stop, call) in trains[run.train].stops.iter().enumerate() {
            if call.departure != NO_LEG && call.regular && call.may_board {
                boardings[call.station].push((index, stop));
            }
        }
    }
    let mut found = Vec::new();
    // Per station the journeys that reach it so far: arrival, minutes, and the run it arrives with
    let mut arrivals: Vec<Vec<(i64, Fewest, i32, usize)>> = vec![Vec::new(); timetable.stations];
    for round in 0..=max_changes {
        for station in 0..timetable.stations {
            for &(index, stop) in &boardings[station] {
                let (train, day) = (&trains[runs[index].train], runs[index].day);
                let departure = at(&runs[index], train.stops[stop].departure);
                let before = if round == 0 {
                    let start = (day, train.stops[stop].departure.div_euclid(60), station);
                    Some(Fewest { minutes: 0, starts: (start, start) })
                        .filter(|_| timetable.starts.contains(&station) && day >= timetable.today)
                } else {
                    let from = departure - i64::from(timetable.max_wait_minutes) * 60;
                    let to = departure - i64::from(timetable.least_wait(&train.stops[stop])) * 60;
                    let first = arrivals[station].partition_point(|&(arrival, ..)| arrival < from);
                    arrivals[station][first..]
                        .iter()
                        .take_while(|&&(arrival, ..)| arrival <= to)
                        .filter(|&&(_, _, from_day, from_train)| (from_train, from_day) != (runs[index].train, day))
                        .filter(|&&(_, _, from_day, _)| !over_clock_change(from_day, day))
                        .map(|&(arrival, fewest, ..)| fewest.after(clock_minutes(arrival, departure)))
                        .reduce(|fewest, other| fewest.and(Some(other)))
                };
                let Some(before) = before else { continue };
                for next in stop + 1..train.stops.len() {
                    let Some(ride) = ride_minutes(&train.stops, stop, next) else { break };
                    let there = &mut runs[index].fewest[next];
                    *there = Some(before.after(ride).and(*there));
                }
            }
        }
        arrivals.iter_mut().for_each(Vec::clear);
        for run in &runs {
            for (stop, call) in trains[run.train].stops.iter().enumerate().skip(1) {
                let ends_here = call.may_alight && !timetable.starts.contains(&call.station);
                if let Some(fewest) = run.fewest[stop].filter(|_| ends_here) {
                    arrivals[call.station].push((at(run, call.arrival), fewest, run.day, run.train));
                }
            }
        }
        arrivals.iter_mut().for_each(|journeys| {
            journeys.sort_unstable_by_key(|&(arrival, fewest, day, train)| (arrival, fewest.minutes, day, train));
        });
        found.push(arrivals.iter().map(|journeys| journeys.iter().map(|journey| journey.1).collect()).collect());
    }
    found
}

fn fastest(reaching: &Reaching) -> Option<i64> {
    reaching.iter().map(|fewest| fewest.minutes).min()
}

/// On how many of the four weeks' days a journey of at most so many minutes reaches the station, and how many
/// departures those have, one per train that arrives, those of two stations apart: only over the days the shown path's
/// timetables cover, if those after them have less than half as many a day. None if a journey's start can't be told:
/// another one takes as long, as where trains of two service days or stations leave in the same minute.
fn frequency(timetable: &Timetable, reaching: &Reaching, most_minutes: i64, covered_days: i32) -> Option<Frequency> {
    if timetable.horizon == Horizon::WholeTimetable {
        return Some(Frequency::default());
    }
    // Per day the stations and minutes of its departures
    let mut departures: BTreeMap<i32, BTreeSet<(usize, i32)>> = BTreeMap::new();
    for fewest in reaching.iter().filter(|fewest| fewest.minutes <= most_minutes) {
        let ((day, minute, station), last) = fewest.starts;
        if (day, minute, station) != last {
            return None;
        }
        departures.entry(day - timetable.today).or_default().insert((station, minute));
    }
    let own = |leaves: &BTreeSet<(usize, i32)>| {
        let just_before = |(station, minute): (usize, i32)| {
            leaves.range((station, minute - SAME_DEPARTURE_MINUTES as i32)..(station, minute)).next()
        };
        leaves.iter().filter(|&&departure| just_before(departure).is_none()).count() as i32
    };
    let within = |days: std::ops::Range<i32>| {
        let counts: Vec<i32> = departures.range(days).map(|(_, leaves)| own(leaves)).collect();
        (counts.len() as u8, counts.iter().sum::<i32>())
    };
    let ((days, count), all_days) = (within(0..HORIZON_DAYS), HORIZON_DAYS as u8);
    let all = Frequency { days, covered_days: all_days, departures: count as u16 };
    if !(1..HORIZON_DAYS).contains(&covered_days) {
        return Some(all);
    }
    let (days, covered) = within(0..covered_days);
    let days_after = HORIZON_DAYS - covered_days;
    let goes_on = (count - covered) * GOES_ON_DIVISOR as i32 * covered_days >= covered * days_after;
    let covered = Frequency { days, covered_days: covered_days as u8, departures: covered as u16 };
    Some(if goes_on { all } else { covered })
}

/// The ride a station reached without a change shows (B26), worked out from the timetable alone: of the rides at most
/// half an hour slower than the fastest, the fastest that runs on at least half as many days as the one that runs most
/// often, counting the trains at the same times; of equally fast ones the first boarded.
fn direct(timetable: &Timetable, station: usize, limit: Option<i32>) -> Option<Taken> {
    let mut rides = Vec::new();
    for (train, stops) in timetable.trains.iter().enumerate().filter(|(_, train)| timetable.rides(train))
        .map(|(train, of)| (train, &of.stops))
    {
        for (board, alight) in (1..stops.len()).flat_map(|alight| (0..alight).map(move |board| (board, alight))) {
            let (from, to) = (&stops[board], &stops[alight]);
            if !timetable.starts.contains(&from.station) || !from.may_board || to.station != station || !to.may_alight {
                continue;
            }
            let Some(minutes) = ride_minutes(stops, board, alight) else { continue };
            let dates = timetable.first_days().filter(|&day| runs(timetable, train, from, to, day)).count();
            let own = timetable.first_days().any(|day| timetable.trains[train].runs_on(day));
            if own && limit.is_none_or(|limit| minutes <= i64::from(limit)) {
                rides.push((minutes, (from.station, from.departure), Taken { train, board, alight }, dates));
            }
        }
    }
    let slowest = rides.iter().map(|ride| ride.0).min()? + i64::from(MAX_SLOWER_MINUTES);
    rides.retain(|ride| ride.0 <= slowest);
    let most = rides.iter().map(|ride| ride.3).max()?;
    rides.iter()
        .filter(|ride| ride.3 * MIN_DAY_SHARE_DIVISOR as usize >= most)
        .min_by_key(|ride| (ride.0, ride.1, ride.2.train, ride.2.board, ride.2.alight))
        .map(|ride| ride.2)
}

/// A ride as a train and the stops where it is boarded and left.
#[derive(Clone, Copy, PartialEq, Debug)]
struct Taken {
    train: usize,
    board: usize,
    alight: usize,
}

/// A path as a journey of the timetable.
struct Journey {
    minutes: i64,
    days: Vec<i32>,
    // How many days from today on it can begin on before one of its trains is past its timetable's end
    covered_days: i32,
}

/// A path's minutes and the days it runs on, worked out from the timetable alone; an error if it is no journey.
fn journey(timetable: &Timetable, rides: &[Taken], station: usize) -> Result<Journey, String> {
    let mut at = rides.first().map_or(station, |ride| timetable.trains[ride.train].stops[ride.board].station);
    if !timetable.starts.contains(&at) {
        return Err(format!("Begins at {at}"));
    }
    let mut day_shift = 0;
    let mut arrived: Option<(i64, usize)> = None;
    let mut minutes = 0;
    let mut legs = Vec::new();
    for ride in rides {
        let stops = &timetable.trains[ride.train].stops;
        let (board, alight) = (&stops[ride.board], &stops[ride.alight]);
        if ride.board >= ride.alight || board.station != at {
            return Err(format!("{ride:?} does not follow from station {at}"));
        }
        if !board.may_board || !alight.may_alight {
            return Err(format!("{ride:?} gets on or off where passengers may not"));
        }
        let Some(ridden) = ride_minutes(stops, ride.board, ride.alight) else {
            return Err(format!("{ride:?} rides over a departure that can't be ridden"));
        };
        let departure = i64::from(board.departure);
        if let Some((arrived, from_train)) = arrived {
            let shift_before = day_shift;
            let waits = |shift: i32| departure + i64::from(shift) * DAY - arrived;
            let fits = |shift: &i32| {
                waits(*shift) >= i64::from(timetable.least_wait(board)) * 60
                    && waits(*shift) <= i64::from(timetable.max_wait_minutes) * 60
            };
            day_shift = (day_shift - 9..=day_shift + 9).find(fits).ok_or("No wait within the limits")?;
            if from_train == ride.train && day_shift == shift_before {
                return Err(format!("{ride:?} changes onto the run it arrives with"));
            }
            minutes += clock_minutes(arrived, departure + i64::from(day_shift) * DAY);
        }
        minutes += ridden;
        arrived = Some((i64::from(alight.arrival) + i64::from(day_shift) * DAY, ride.train));
        at = alight.station;
        legs.push((ride.train, board, alight, day_shift));
    }
    if at != station {
        return Err(format!("Ends at {at}"));
    }
    let days = timetable.first_days()
        .filter(|day| legs.iter().all(|&(train, board, alight, shift)| {
            timetable.days_of(&timetable.trains[train]).contains(&(day + shift))
                && runs(timetable, train, board, alight, day + shift)
        }))
        .filter(|day| legs.windows(2).all(|two| !over_clock_change(day + two[0].3, day + two[1].3)))
        .collect();
    let covered = legs.iter().map(|&(train, _, _, shift)| timetable.covered_days(train).saturating_sub(shift)).min();
    Ok(Journey { minutes, days, covered_days: covered.unwrap_or(i32::MAX) })
}

/// Whether a train of the mode and of the ridden one's phase of the clocks leaves the board stop's station when it does
/// and is then at the alight stop's when it is, and passengers may get on and off there.
fn runs(timetable: &Timetable, ridden: usize, board: &Stop, alight: &Stop, day: i32) -> bool {
    let phase = timetable.trains[ridden].quality >> 3;
    let of_phase = timetable.trains.iter().filter(|train| train.quality >> 3 == phase);
    of_phase.filter(|train| timetable.rides(train) && train.runs_on(day)).any(|train| {
        // The ridden train itself counts at any visit
        if [board, alight].iter().all(|call| train.stops.iter().any(|stop| std::ptr::eq(stop, *call))) {
            return true;
        }
        (0..train.stops.len())
            .filter(|&stop| {
                let twin = &train.stops[stop];
                twin.station == board.station && twin.departure == board.departure && twin.may_board
            })
            .any(|stop| {
                // The first later call there, over legs the train has
                (stop + 1..train.stops.len())
                    .take_while(|&later| train.stops[later - 1].departure != NO_LEG)
                    .find(|&later| train.stops[later].station == alight.station)
                    .is_some_and(|later| {
                        train.stops[later].arrival == alight.arrival && train.stops[later].may_alight
                    })
            })
    })
}

fn random_days(random: &mut Random) -> Option<Vec<i32>> {
    let horizon = TODAY..TODAY + HORIZON_DAYS + 2;
    match random.below(8) {
        0..=2 => Some(horizon.collect()),
        3 => Some(horizon.filter(|day| (day + 3) % 7 < 5).collect()),
        4 => Some(horizon.filter(|day| (day + 3) % 7 >= 5).collect()),
        5 => Some(vec![TODAY + HORIZON_DAYS - 1]),
        6 => Some(vec![TODAY + random.below(4) as i32]),
        _ => {
            let bits = random.below(1 << 32);
            Some(horizon.enumerate().filter(|(i, _)| bits >> i & 1 == 1).map(|(_, day)| day).collect())
        }
    }
}

/// Whether passengers may board and leave at a stop: one in 16 each is for boarding only, for leaving only and closed.
fn random_access(random: &mut Random) -> (bool, bool) {
    match random.below(16) {
        0 => (true, false),
        1 => (false, true),
        2 => (false, false),
        _ => (true, true),
    }
}

/// One train in four leaves its first stop one or two days after its service day, as American evening trains do on the
/// reference clock. Half of the timetables run on whole minutes, the others on half ones, as Czechia and Poland publish
/// theirs.
fn random_timetable(random: &mut Random) -> Timetable {
    let stations = 4 + random.below(6) as usize;
    let half_minutes = 1 + random.below(2);
    let half_minute = |random: &mut Random| 30 * random.below(half_minutes) as i32;
    let mut trains: Vec<Train> = Vec::new();
    // Getting far with short trains along a line takes many changes; between stations picked at random hardly any
    // journey needs three
    let along_a_line = random.below(4) == 0;
    let (stations, train_count, most_stops) =
        if along_a_line { (stations + 9, 60 + random.below(60), 4) } else { (stations, 4 + random.below(22), 6) };
    for _ in 0..train_count {
        if !trains.is_empty() && random.below(6) == 0 {
            // A twin: the same train, perhaps on other days or with a later end
            let mut twin = trains[random.below(trains.len() as u64) as usize].clone();
            twin.days = random_days(random);
            if random.below(2) == 0 {
                twin.stops.last_mut().unwrap().arrival += 60 * (1 + random.below(20) as i32);
            }
            if random.below(2) == 0 {
                for stop in &mut twin.stops {
                    (stop.may_board, stop.may_alight) = random_access(random);
                }
            }
            trains.push(twin);
            continue;
        }
        let stop_count = 2 + random.below(most_stops - 1) as usize;
        let days_later = [0, 0, 0, 0, 0, 0, 1, 2][random.below(8) as usize];
        let mut seconds = days_later * DAY as i32 + 60 * random.below(24 * 60) as i32 + half_minute(random);
        let slowest_hop = if !along_a_line && random.below(4) == 0 { 500 } else { 90 };
        let mut stops: Vec<Stop> = Vec::new();
        while stops.len() < stop_count {
            let station = match stops.last() {
                Some(last) if along_a_line => (last.station + 1 + random.below(2) as usize) % stations,
                _ => random.below(stations as u64) as usize,
            };
            if stops.last().is_some_and(|stop| stop.station == station) {
                continue;
            }
            let arrival = if stops.is_empty() { NO_LEG } else { seconds };
            seconds += 60 * random.below(8) as i32 + half_minute(random);
            let last = stops.len() == stop_count - 1;
            let (may_board, may_alight) = random_access(random);
            stops.push(Stop {
                station,
                arrival,
                departure: if last { NO_LEG } else { seconds },
                regular: random.below(40) != 0,
                may_board,
                may_alight,
                check_in: false,
            });
            seconds += 60 * (1 + random.below(slowest_hop) as i32) + half_minute(random);
        }
        let days = random_days(random);
        trains.push(Train { stops, days, quality: if random.below(12) != 0 { 0 } else { 0b100 } });
    }
    let (min_wait_minutes, max_wait_minutes) =
        [(0, 180), (5, 180), (0, 360), (30, 60), (5, 30)][random.below(5) as usize];
    let start = trains[0].stops[0].station;
    // Some trains have no calendar: they run every day
    for train in &mut trains {
        if random.below(16) == 0 {
            train.days = None;
        }
    }
    Timetable {
        stations,
        trains,
        starts: vec![start],
        min_wait_minutes,
        max_wait_minutes,
        mode: Mode::Live,
        horizon: Horizon::FourWeeks,
        today: TODAY,
        whole: false,
        reference_days: HORIZON_DAYS,
        change_minutes: Vec::new(),
        check_in_minutes: Vec::new(),
        feed_ends: Vec::new(),
    }
}

/// Stations that need more than the search's wait at a change, and in half of them some departures with check-in: of
/// single stops, as a train's to Great Britain are before it crosses, or of all stops of some trains, as those of an
/// operator whose minutes count for its own trains only.
fn add_change_times(timetable: &mut Timetable, others: &mut Random) {
    let minutes = |others: &mut Random, most: u64| {
        if others.below(2) == 0 { 0 } else { 1 + others.below(most) as u8 }
    };
    timetable.change_minutes = (0..timetable.stations).map(|_| minutes(others, 40)).collect();
    if others.below(2) == 0 {
        return;
    }
    timetable.check_in_minutes = (0..timetable.stations).map(|_| minutes(others, 90)).collect();
    let whole_trains = others.below(2) == 0;
    for train in &mut timetable.trains {
        let of_the_operator = whole_trains && others.below(3) == 0;
        for stop in &mut train.stops {
            let checks_in = of_the_operator || !whole_trains && others.below(3) == 0;
            stop.check_in = checks_in && timetable.check_in_minutes[stop.station] > 0;
        }
    }
}

/// Makes the start a city of up to four stations, from which trains leave to the same places in the same minute.
fn add_city_stations(timetable: &mut Timetable, others: &mut Random) {
    for _ in 0..1 + others.below(3) {
        timetable.starts.push(others.below(timetable.stations as u64) as usize);
    }
    for index in 0..timetable.trains.len() {
        let mut train = timetable.trains[index].clone();
        let station = timetable.starts[others.below(timetable.starts.len() as u64) as usize];
        let (first, second) = (train.stops[0].station, train.stops[1].station);
        if others.below(2) == 0 && timetable.starts.contains(&first) && second != station {
            train.stops[0].station = station;
            train.stops.last_mut().unwrap().arrival += 60 * others.below(20) as i32;
            timetable.trains.push(train);
        }
    }
}

/// Leaves out trains, stops and days as long as the fault stays.
fn smallest(timetable: &Timetable, still_wrong: &dyn Fn(&Timetable) -> bool) -> Timetable {
    let mut smallest = timetable.clone();
    // Half of the trains at once, then ever smaller parts: one by one takes minutes in a large timetable
    let mut part = smallest.trains.len() / 2;
    while part > 0 {
        let mut from = 0;
        while from < smallest.trains.len() {
            let mut without = smallest.clone();
            without.trains.drain(from..(from + part).min(smallest.trains.len()));
            if still_wrong(&without) {
                smallest = without;
            } else {
                from += part;
            }
        }
        part /= 2;
    }
    loop {
        let mut smaller: Vec<Timetable> = Vec::new();
        for train in 0..smallest.trains.len() {
            let mut without = smallest.clone();
            without.trains.remove(train);
            smaller.push(without);
            for stop in 0..smallest.trains[train].stops.len() {
                let mut without = smallest.clone();
                let stops = &mut without.trains[train].stops;
                stops.remove(stop);
                if stops.len() < 2 || stops.windows(2).any(|pair| pair[0].station == pair[1].station) {
                    continue;
                }
                stops[0].arrival = NO_LEG;
                stops.last_mut().unwrap().departure = NO_LEG;
                smaller.push(without);
            }
            let days = smallest.trains[train].days.clone().unwrap_or(smallest.first_days().collect());
            // Fewer days of a weekly train would make it one the reference can't answer for over the whole timetable
            let weekly = smallest.horizon == Horizon::WholeTimetable;
            if !weekly && (smallest.trains[train].days.is_none() || days.len() > 1) {
                let half = days.len() / 2;
                for fewer in [&days[..half], &days[half..]] {
                    let mut without = smallest.clone();
                    without.trains[train].days = Some(fewer.to_vec());
                    smaller.push(without);
                }
            }
        }
        for start in (0..smallest.starts.len()).filter(|_| smallest.starts.len() > 1) {
            let mut without = smallest.clone();
            without.starts.remove(start);
            smaller.push(without);
        }
        match smaller.into_iter().find(|timetable| still_wrong(timetable)) {
            Some(found) => smallest = found,
            None => return smallest,
        }
    }
}

fn clock(seconds: i32) -> String {
    if seconds == NO_LEG {
        return "-".to_string();
    }
    format!("{:02}:{:02}:{:02}", seconds / 3600, seconds / 60 % 60, seconds % 60)
}

fn print(timetable: &Timetable) -> String {
    let mut text = format!("starts {:?}, wait {}-{} min, {:?}, {:?}, whole {}, change {:?}, check-in {:?}\n",
                           timetable.starts, timetable.min_wait_minutes, timetable.max_wait_minutes, timetable.mode,
                           timetable.horizon, timetable.whole, timetable.change_minutes, timetable.check_in_minutes);
    for train in &timetable.trains {
        let days = train.days.as_ref().map(|days| days.iter().map(|day| day - timetable.today).collect::<Vec<_>>());
        let days = days.map(|days| days.into_iter().take(40).collect::<Vec<_>>());
        text.push_str(&format!("  quality {} days {days:?}:", train.quality));
        for stop in &train.stops {
            text.push_str(&format!("  {} {}/{}{}{}{}{}", stop.station, clock(stop.arrival), clock(stop.departure),
                                   if stop.regular { "" } else { "(rare)" },
                                   if stop.may_board { "" } else { "(no boarding)" },
                                   if stop.may_alight { "" } else { "(no leaving)" },
                                   if stop.check_in { "(check-in)" } else { "" }));
        }
        text.push('\n');
    }
    text
}

#[derive(Clone, Copy, PartialEq, Eq, Debug, PartialOrd, Ord)]
enum Fault {
    /// The search misses a station it can reach
    Lost,
    /// It finds one no train reaches, or with fewer changes than any does
    Phantom,
    /// It takes more changes than it has to
    MoreChanges,
    /// Its path is no journey, or of another length
    BrokenPath,
    /// Its path runs on no day
    NoDay,
    /// Its path is too long: beyond the limit, or half an hour slower than the fastest
    TooSlow,
    /// Its rounds don't report each station once, with rising changes, as its path ends
    Streamed,
    /// Without a change it shows another ride than [`direct`]
    OtherRide,
    /// The columns the server reads don't hold the search's rides
    Columns,
    /// It counts other days or departures of journeys like the path's than there are
    Frequency,
}

struct Difference {
    fault: Fault,
    station: usize,
    max_transfers: usize,
    limit: Option<i32>,
    detail: String,
}

/// The changes and minutes to search within. With few changes the last rounds only ride what still leads somewhere new;
/// from two changes on the first stations come from a search without any.
const SEARCHES: [(usize, Option<i32>); 10] = [(MAX_TRANSFERS, None), (0, None), (1, None), (2, None), (3, None),
                                              (5, None), (MAX_TRANSFERS, Some(60)), (3, Some(180)),
                                              (MAX_TRANSFERS, Some(600)), (MAX_TRANSFERS, Some(2_000))];

/// Whether the station's label and those before it name the path's rides, with their minutes and changes.
fn columns_hold(timetable: &Timetable, columns: &ResultColumns, station: usize, path: Path, rides: &[Taken])
                -> Result<(), String> {
    let mut label = columns.label_of[station];
    if label < 0 {
        return Err("no label".to_string());
    }
    let mut minutes = i64::from(path.minutes);
    for (ride, taken) in rides.iter().enumerate().rev() {
        let at = usize::try_from(label).map_err(|_| "too few labels")?;
        let held = Taken {
            train: columns.trip[at] as usize,
            board: columns.board_idx[at] as usize,
            alight: columns.alight_idx[at] as usize,
        };
        if held != *taken || usize::from(columns.transfers[at]) != ride {
            return Err(format!("label {held:?} with {} changes for ride {ride} {taken:?}", columns.transfers[at]));
        }
        if ride + 1 < rides.len() {
            let station = timetable.trains[taken.train].stops[taken.alight].station;
            minutes = journey(timetable, &rides[..=ride], station)?.minutes;
        }
        if i64::from(columns.duration_minutes[at]) != minutes {
            return Err(format!("label of ride {ride} takes {} min, not {minutes}", columns.duration_minutes[at]));
        }
        label = columns.previous[at];
    }
    if label >= 0 { Err("too many labels".to_string()) } else { Ok(()) }
}

/// Runs a search round by round, as the server and the browser do, and answers the stations it reports wrongly.
fn misreported(table: &Table, scratch: &mut Scratch, query: Query) -> Vec<(usize, String)> {
    let path = |scratch: &Scratch, station| {
        scratch.path(station, query.max_transfers).map(|path| (path.transfers, path.minutes))
    };
    let mut rounds = Rounds::new(query);
    let mut reported = vec![None; table.station_count];
    let (mut call, mut wrong) = (0, Vec::new());
    while let Some(found) = rounds.next(table, scratch) {
        for station in found.into_iter().map(|station| station as usize) {
            let found = path(scratch, station);
            match found {
                Some((transfers, _)) if reported[station].is_none() && usize::from(transfers) == call => {}
                _ => wrong.push((station, format!("reports {found:?} after {:?}", reported[station]))),
            }
            reported[station] = found;
        }
        call += 1;
    }
    for (station, &reported) in reported.iter().enumerate() {
        if reported != path(scratch, station) {
            wrong.push((station, format!("reported {reported:?}, ends with {:?}", path(scratch, station))));
        }
    }
    wrong
}

fn differences(timetable: &Timetable, threads: usize) -> Vec<Difference> {
    let reaching = reaching(timetable, MAX_TRANSFERS);
    let runs_after = timetable.trains.iter().any(|train| train.runs_from(timetable.first_days().end));
    let table = timetable.table(timetable.horizon, &timetable.columns());
    let mut scratch = Scratch::new(&table, threads);
    let mut differences = Vec::new();
    for (max_transfers, limit) in SEARCHES {
        let query = timetable.query(max_transfers, limit);
        for (station, detail) in misreported(&table, &mut scratch, query) {
            differences.push(Difference { fault: Fault::Streamed, station, max_transfers, limit, detail });
        }
        let columns = ResultColumns::of(&table, &scratch);
        for station in (0..timetable.stations).filter(|station| !timetable.starts.contains(station)) {
            let within = |minutes: i64| limit.is_none_or(|limit| minutes <= i64::from(limit));
            let expected = (0..=max_transfers)
                .find_map(|changes| {
                    fastest(&reaching[changes][station]).filter(|&minutes| within(minutes)).map(|m| (changes, m))
                });
            let mut add = |fault, detail| differences.push(Difference { fault, station, max_transfers, limit, detail });
            let path = scratch.path(station, max_transfers);
            let (path, (changes, shortest)) = match (path, expected) {
                (None, None) => continue,
                (None, Some(expected)) => {
                    add(Fault::Lost, format!("{expected:?} changes and minutes"));
                    continue;
                }
                (Some(path), None) => {
                    add(Fault::Phantom, format!("{} changes, {} min", path.transfers, path.minutes));
                    continue;
                }
                (Some(path), Some(expected)) => (path, expected),
            };
            let (shown, minutes) = (usize::from(path.transfers), i64::from(path.minutes));
            if shown != changes {
                let fault = if shown < changes { Fault::Phantom } else { Fault::MoreChanges };
                add(fault, format!("{shown} changes, not {changes}"));
            } else if !within(minutes) || minutes > shortest + i64::from(MAX_SLOWER_MINUTES) || minutes < shortest {
                add(Fault::TooSlow, format!("{minutes} min, the fastest {shortest}"));
            }
            let mut rides: Vec<Taken> = scratch.rides_back(path).map(|(ride, left_at)| {
                let (board, alight) =
                    (table.departures.place(ride.departure as usize), table.arrivals.place(left_at as usize));
                let train = table.trip_id[trip_of(board)] as usize;
                let before: usize = timetable.trains[..train].iter().map(|train| train.stops.len()).sum();
                Taken { train, board: table.event(board) - before, alight: table.event(alight) - before }
            }).collect();
            rides.reverse();
            if let Err(error) = columns_hold(timetable, &columns, station, path, &rides) {
                add(Fault::Columns, error);
            }
            if changes == 0 && shown == 0 {
                let expected = direct(timetable, station, limit);
                // Of a city's trains with the same stations and times the search may name another: a train boarded at a
                // later one of its stations hides itself at the earlier one, if that one's turn comes after
                let calls = |ride: Taken| {
                    let stops = &timetable.trains[ride.train].stops;
                    let (board, alight) = (&stops[ride.board], &stops[ride.alight]);
                    (board.station, board.departure, alight.station, alight.arrival)
                };
                let shown = rides.first().copied();
                let named_alike = timetable.starts.len() > 1 && shown.map(calls) == expected.map(calls);
                if shown != expected && !named_alike {
                    add(Fault::OtherRide, format!("{rides:?}, not {expected:?}"));
                }
            }
            let estimated = rides.iter().any(|ride| timetable.trains[ride.train].quality & 0b111 != 0);
            if scratch.is_estimated(&table, path) != estimated {
                add(Fault::BrokenPath, format!("{rides:?} marked estimated: {}", !estimated));
            }
            if rides.len() != shown + 1 {
                add(Fault::BrokenPath, format!("{rides:?} for {shown} changes"));
            }
            let journey = match journey(timetable, &rides, station) {
                Ok(journey) => journey,
                Err(error) => {
                    add(Fault::BrokenPath, error);
                    continue;
                }
            };
            if journey.minutes != minutes {
                add(Fault::BrokenPath, format!("{minutes} min, not {}", journey.minutes));
            } else if journey.days.is_empty() {
                add(Fault::NoDay, format!("{rides:?}"));
            }
            let most_minutes = most_minutes(shortest as i32).min(limit.unwrap_or(i32::MAX)).into();
            // Trains of the days after the four weeks add to it (`the_last_evenings_count`)
            let frequency = frequency(timetable, &reaching[changes][station], most_minutes, journey.covered_days)
                .filter(|_| shown == changes && !runs_after);
            if frequency.is_some_and(|frequency| frequency != path.frequency) {
                add(Fault::Frequency, format!("{:?}, not {frequency:?}", path.frequency));
            }
        }
    }
    differences
}

/// A [`random_timetable`] with what the digest's don't have: estimated trains, the theoretical mode for every fourth
/// and stops without a departure inside a trip. Drawn from numbers of its own, so that the digest stays comparable.
fn varied(numbers: &mut Random, others: &mut Random, index: usize) -> Timetable {
    let mut timetable = random_timetable(numbers);
    if index % 4 == 3 {
        timetable.mode = Mode::Theoretical;
    }
    timetable.whole = index % 2 == 1;
    for train in &mut timetable.trains {
        if others.below(4) == 0 {
            train.quality = [1, 2, 0b101][others.below(3) as usize];
        }
        if others.below(6) == 0 {
            train.quality |= [0b1000, 0b10000][others.below(2) as usize];
        }
        vary_times(&mut train.stops, others);
        if let Some(days) = train.days.as_mut().filter(|_| others.below(4) == 0) {
            // Days before today, and after the last a journey can begin on
            days.extend([TODAY - 1 - others.below(5) as i32, TODAY + HORIZON_DAYS + others.below(12) as i32]);
        }
    }
    if index % 3 == 1 {
        // The clocks change 23 days after TODAY, when few of the trains that run on one day do
        timetable.today += BEFORE_CLOCK_CHANGE;
        timetable.trains.iter_mut().filter_map(|train| train.days.as_mut()).flatten()
            .for_each(|day| *day += BEFORE_CLOCK_CHANGE);
    }
    if index % 10 == 4 {
        weekly(&mut timetable, MONDAY, others);
    } else if index % 10 == 9 {
        seasonal(&mut timetable, others);
    }
    let train = &timetable.trains[others.below(timetable.trains.len() as u64) as usize];
    if others.below(3) == 0 {
        timetable.starts = vec![train.stops[others.below(train.stops.len() as u64) as usize].station];
    }
    if index % 3 == 2 {
        add_city_stations(&mut timetable, others);
    }
    if others.below(8) == 0 {
        let wait = 10 * others.below(2) as i32;
        (timetable.min_wait_minutes, timetable.max_wait_minutes) = (wait, wait);
    }
    if others.below(3) == 0 {
        add_change_times(&mut timetable, others);
    }
    if index % 2 == 0 && timetable.horizon == Horizon::FourWeeks {
        // How often a station is reached can only be told exactly without trains after the four weeks
        let first_days = timetable.first_days();
        for train in &mut timetable.trains {
            train.days.get_or_insert_with(|| first_days.clone().collect()).retain(|&day| day < first_days.end);
        }
    }
    if others.below(2) == 0 {
        // Two feeds, whose trains may run on after the end all the same, as another feed's copies do
        let ends = |others: &mut Random| timetable.today - 2 + others.below(40) as i32;
        timetable.feed_ends = vec![(0, ends(others)), (timetable.trains.len() / 2, ends(others))];
    }
    timetable
}

/// Seconds, stops without a departure inside the trip, stations called at twice in a row, legs that take no time, and
/// times that run back, within the hour or far beyond it.
fn vary_times(stops: &mut [Stop], others: &mut Random) {
    let shift = if others.below(4) == 0 { others.below(60) as i32 } else { 0 };
    let moved = |time: &mut i32, by: i32| {
        if *time != NO_LEG {
            *time = (*time + by).max(0);
        }
    };
    for stop in stops.iter_mut() {
        moved(&mut stop.arrival, shift);
        moved(&mut stop.departure, shift);
        // Legs are a minute or more, so a departure some seconds later stays before the next arrival
        if others.below(8) == 0 {
            moved(&mut stop.departure, others.below(30) as i32);
        }
    }
    let last = stops.len() - 1;
    for stop in 1..=last {
        if others.below(30) == 0 {
            stops[stop].station = stops[stop - 1].station;
        }
        let departed = stops[stop - 1].departure;
        if others.below(30) == 0 && departed != NO_LEG {
            stops[stop].arrival = departed;
        }
        let back = |others: &mut Random| {
            let far = others.below(4) == 0;
            60 * if far { 61 + others.below(600) as i32 } else { 1 + others.below(60) as i32 }
        };
        if others.below(40) == 0 && departed != NO_LEG {
            stops[stop].arrival = (departed - back(others)).max(0);
        }
        if stop < last && others.below(60) == 0 {
            stops[stop].departure = (stops[stop].arrival - back(others)).max(0);
        }
        if stop < last && others.below(40) == 0 {
            stops[stop].departure = NO_LEG;
        }
    }
}

const BEFORE_CLOCK_CHANGE: i32 = 21;

// The first Monday after TODAY, and the days the whole timetable tells apart from it on
const MONDAY: i32 = TODAY + 3;
const PERIOD_DAYS: i32 = 9 * 6 * 7;

/// Over the whole timetable from a Monday on, with trains that run on the same weekdays every week: a search over the
/// first four weeks answers for it.
fn weekly(timetable: &mut Timetable, monday: i32, others: &mut Random) {
    (timetable.horizon, timetable.today) = (Horizon::WholeTimetable, monday);
    for train in &mut timetable.trains {
        let weekdays = [0b111_1111, 0b001_1111, 0b110_0000, 1 << others.below(7), others.below(128)];
        let weekdays = weekdays[others.below(5) as usize];
        if train.days.is_some() {
            train.days = Some((monday..monday + PERIOD_DAYS)
                .filter(|day| weekdays >> ((day - monday) % 7) & 1 != 0).collect());
        }
    }
}

// Four weeks after MONDAY: no clocks change in the period that follows
const SEASONAL_MONDAY: i32 = MONDAY + 28;

/// As [`weekly`], but the trains of two phases of the clocks run in other halves of every period, so never on the same
/// date, as the two parts of a zone's trains don't (#454). All run by day, so no change is over the night between the
/// halves, which the masks of weekdays can't tell from any other. A train without calendar runs on all of its half: a
/// change is checked against the one before it only, so a train of every date would join the halves.
fn seasonal(timetable: &mut Timetable, others: &mut Random) {
    weekly(timetable, SEASONAL_MONDAY, others);
    timetable.reference_days = PERIOD_DAYS / 9;
    let by_day = |seconds: &mut i32| {
        if *seconds != NO_LEG {
            *seconds = (DAY / 4 + i64::from(*seconds) % (DAY / 2)) as i32;
        }
    };
    for train in &mut timetable.trains {
        let phase = others.below(2) as i32;
        train.quality = train.quality & 0b111 | [0, 0b1_0000][phase as usize];
        let days = train.days.get_or_insert_with(|| (SEASONAL_MONDAY..SEASONAL_MONDAY + PERIOD_DAYS).collect());
        days.retain(|day| (day - SEASONAL_MONDAY) / (3 * DAYS_PER_WEEK) % 2 == phase);
        train.stops.iter_mut().for_each(|stop| {
            by_day(&mut stop.arrival);
            by_day(&mut stop.departure);
        });
    }
}

/// The smallest timetable that still has the fault, with one of its differences.
fn example(timetable: &Timetable, threads: usize, fault: Fault) -> String {
    let faulty = |timetable: &Timetable| {
        differences(timetable, threads).into_iter().find(|difference| difference.fault == fault)
    };
    let smallest = smallest(timetable, &|timetable| faulty(timetable).is_some());
    let Difference { station, max_transfers, limit, detail, .. } = faulty(&smallest).unwrap();
    let search = format!("up to {max_transfers} changes, limit {limit:?}");
    format!("{fault:?}: station {station}, {search}: {detail}\n{}", print(&smallest))
}

fn workers() -> usize {
    std::thread::available_parallelism().map_or(1, usize::from)
}

/// Works out a digest's lines on all processors and prints them in order.
pub(super) fn print_lines(count: usize, line: impl Fn(usize) -> String + Sync) {
    let next = std::sync::atomic::AtomicUsize::new(0);
    let done = std::sync::Mutex::new(vec![String::new(); count]);
    std::thread::scope(|scope| {
        for _ in 0..workers() {
            scope.spawn(|| loop {
                let job = next.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                if job >= count {
                    break;
                }
                let text = line(job);
                done.lock().unwrap()[job] = text;
            });
        }
    });
    done.into_inner().unwrap().iter().for_each(|line| println!("{line}"));
}

const TIMETABLES: usize = 1_000;
const SEED: u64 = 11;

#[test]
fn random_timetables_give_what_a_search_without_shortcuts_finds() {
    let (mut numbers, mut others) = (Random(SEED), Random(SEED + 1));
    let timetables: Vec<Timetable> = (0..TIMETABLES).map(|index| varied(&mut numbers, &mut others, index)).collect();
    let threads = |index: usize| 1 + index % 4;
    // Side by side; each thread stops at its first wrong one, and the first of all is shown
    let workers = workers();
    let wrong = std::thread::scope(|scope| {
        let found: Vec<_> = (0..workers).map(|first| {
            let (timetables, threads) = (&timetables, &threads);
            scope.spawn(move || {
                (first..TIMETABLES).step_by(workers).find_map(|index| {
                    let fault = differences(&timetables[index], threads(index)).first()?.fault;
                    Some((index, fault))
                })
            })
        }).collect();
        found.into_iter().filter_map(|worker| worker.join().unwrap()).min()
    });
    if let Some((index, fault)) = wrong {
        panic!("{}", example(&timetables[index], threads(index), fault));
    }
}

/// A city finds the stations that the searches from each of its stations find together, each with the fewest changes
/// any of them needs (#423), and never one faster than the fastest there is. Which journey it shows is chosen among
/// those from all of them, so its minutes can be others than the best of the separate searches'.
#[test]
fn a_city_finds_what_the_searches_from_its_stations_find_together() {
    let (mut numbers, mut others) = (Random(SEED + 2), Random(SEED + 3));
    let mut found = 0;
    for index in 0..TIMETABLES {
        let mut timetable = varied(&mut numbers, &mut others, index);
        // A train of yesterday that is only caught after a change at another of the city's stations is no start there
        let first_days = timetable.first_days();
        for days in timetable.trains.iter_mut().filter_map(|train| train.days.as_mut()) {
            days.retain(|day| *day >= first_days.start);
        }
        if timetable.starts.len() == 1 {
            continue;
        }
        let table = timetable.table(timetable.horizon, &timetable.columns());
        let (mut of_city, mut of_station) = (Scratch::new(&table, 1), Scratch::new(&table, 1));
        for (max_transfers, limit) in [(MAX_TRANSFERS, None), (1, None), (3, Some(180))] {
            let query = timetable.query(max_transfers, limit);
            run(&table, &mut of_city, query);
            let mut together: Vec<Option<u8>> = vec![None; timetable.stations];
            for &start in &timetable.starts {
                run(&table, &mut of_station, Query { start, ..query });
                for (station, fewest) in together.iter_mut().enumerate() {
                    let changes = of_station.path(station, max_transfers).map(|path| path.transfers);
                    *fewest = [*fewest, changes].into_iter().flatten().min();
                }
            }
            for station in (0..timetable.stations).filter(|station| !timetable.starts.contains(station)) {
                let changes = of_city.path(station, max_transfers).map(|path| path.transfers);
                assert_eq!(changes, together[station], "station {station}, up to {max_transfers} changes, limit \
                                                        {limit:?}\n{}", print(&timetable));
                found += usize::from(changes.is_some());
            }
        }
    }
    assert!(found > 1_000, "only {found} stations found");
}

/// Explores rather than checks: how often each fault turns up, with the smallest timetable of the first ones.
#[test]
#[ignore = "exploration: ORACLE_COUNT=100000 cargo test --release -- --ignored --nocapture search::oracle::survey"]
fn survey() {
    let number = |name: &str, default: u64| std::env::var(name).map_or(default, |value| value.parse().unwrap());
    let seed = number("ORACLE_SEED", 1) * 7_919;
    let (mut numbers, mut others) = (Random(seed), Random(seed + 1));
    let mut seen: std::collections::BTreeMap<(Fault, Option<i32>), u64> = Default::default();
    let count = number("ORACLE_COUNT", 20_000);
    for index in 0..count {
        let (timetable, threads) = (varied(&mut numbers, &mut others, index as usize), 1 + index as usize % 4);
        for Difference { fault, limit, .. } in differences(&timetable, threads) {
            let times = seen.entry((fault, limit)).or_default();
            *times += 1;
            if *times <= number("ORACLE_SHOW", 1) {
                println!("{}", example(&timetable, threads, fault));
            }
        }
    }
    println!("{count} timetables; stations per fault and limit: {seen:?}");
}

/// What the handwritten timetables share.
fn plain() -> Timetable {
    Timetable {
        stations: 0,
        trains: Vec::new(),
        starts: vec![0],
        min_wait_minutes: 0,
        max_wait_minutes: 180,
        mode: Mode::Live,
        horizon: Horizon::FourWeeks,
        today: TODAY,
        whole: false,
        reference_days: HORIZON_DAYS,
        change_minutes: Vec::new(),
        check_in_minutes: Vec::new(),
        feed_ends: Vec::new(),
    }
}

/// A train that runs every day, with its stops' stations, arrivals and departures.
fn daily(stops: &[(usize, i32, i32)]) -> Train {
    let stops = stops.iter().map(|&(station, arrival, departure)| {
        Stop { station, arrival, departure, regular: true, may_board: true, may_alight: true, check_in: false }
    });
    Train { stops: stops.collect(), days: Some((TODAY..TODAY + HORIZON_DAYS).collect()), quality: 0 }
}

/// Whoever leaves on the last evening changes to a train of the day after the four weeks, which the search looks at for
/// no journey: it counts all the same.
#[test]
fn the_last_evenings_count() {
    let hour = 3_600;
    let mut evening = daily(&[(0, NO_LEG, 22 * hour), (1, 23 * hour, NO_LEG)]);
    evening.days = Some((TODAY..TODAY + 40).filter(|day| day % 7 == (TODAY + HORIZON_DAYS - 1) % 7).collect());
    let mut night = daily(&[(1, NO_LEG, hour / 2), (2, hour, NO_LEG)]);
    night.days = Some((TODAY..TODAY + 40).collect());
    let timetable = Timetable { stations: 3, trains: vec![evening, night], ..plain() };
    let table = timetable.table(Horizon::FourWeeks, &timetable.columns());
    let mut scratch = Scratch::new(&table, 1);
    run(&table, &mut scratch, timetable.query(1, None));
    let counted = scratch.path(2, 1).unwrap().frequency;
    assert_eq!(counted, Frequency { days: 4, covered_days: 28, departures: 4 });
}

/// A train an hour slower than one that takes four counts, though it is too slow to be the path shown; one slower still
/// doesn't.
#[test]
fn trains_up_to_a_quarter_slower_than_the_fastest_count() {
    let hour = 3_600;
    let of_minutes = |start: i32, minutes: i32| daily(&[(0, NO_LEG, start), (1, start + 60 * minutes, NO_LEG)]);
    let fastest = on_days(of_minutes(8 * hour, 240), 0..9);
    let trains = vec![fastest, of_minutes(9 * hour, 300), of_minutes(10 * hour, 301)];
    let timetable = Timetable { stations: 2, trains, ..plain() };
    let table = timetable.table(Horizon::FourWeeks, &timetable.columns());
    let mut scratch = Scratch::new(&table, 1);
    run(&table, &mut scratch, timetable.query(0, None));
    let path = scratch.path(1, 0).unwrap();
    assert_eq!((path.minutes, path.frequency), (240, Frequency { days: 28, covered_days: 28, departures: 37 }));
}

/// Of feeders whose journeys started at the same time the latest to arrive is changed from, whatever else arrives: a
/// search with a change more also keeps a feeder of other weeks, which only its path to station 4 needs, and has to show
/// the same way to station 2, as it answers for the search with fewer changes (#460).
#[test]
fn of_equally_late_starts_the_latest_feeder_is_changed_from_whatever_else_arrives() {
    let clock = |hours: i32, minutes: i32| (hours * 60 + minutes) * 60;
    let (weeks, later) = (TODAY..TODAY + 21, TODAY + 21..TODAY + HORIZON_DAYS);
    let train = |from: usize, departs: i32, to: usize, arrives: i32, days: std::ops::Range<i32>| {
        let train = daily(&[(from, NO_LEG, departs), (to, arrives, NO_LEG)]);
        Train { days: Some(days.collect()), ..train }
    };
    let trains = vec![
        train(0, clock(10, 0), 1, clock(10, 30), weeks.clone()),
        train(0, clock(10, 0), 1, clock(10, 50), weeks.clone()),
        train(1, clock(11, 30), 2, clock(12, 0), weeks),
        train(0, clock(10, 0), 1, clock(10, 55), later.clone()),
        train(1, clock(11, 35), 3, clock(11, 50), later.clone()),
        train(3, clock(12, 0), 4, clock(12, 30), later),
        // Station 3 without a change, too long before the train to station 4 to change to it
        daily(&[(0, NO_LEG, clock(7, 0)), (3, clock(7, 30), NO_LEG)]),
    ];
    let timetable = Timetable { stations: 5, trains, ..plain() };
    let table = timetable.table(Horizon::FourWeeks, &timetable.columns());
    for max_transfers in [1, 2] {
        let mut scratch = Scratch::new(&table, 1);
        run(&table, &mut scratch, timetable.query(max_transfers, None));
        let path = scratch.path(2, 1).expect("a path to station 2");
        let taken: Vec<u32> = scratch.rides_back(path)
            .map(|(ride, _)| table.trip_id[trip_of(table.departures.place(ride.departure as usize))]).collect();
        // The train to station 2 and, before it, the feeder that arrives at 10:50
        assert_eq!(taken, [2, 1], "{max_transfers} changes");
    }
}

/// A train that left the evening before and calls at 25:10, reached at 01:00 of the next service day.
#[test]
fn a_night_train_that_left_the_evening_before_is_caught_after_midnight() {
    let trains = vec![
        daily(&[(0, NO_LEG, 1_800), (1, 3_600, NO_LEG)]),
        daily(&[(2, NO_LEG, 79_200), (1, 90_000, 90_600), (3, 97_200, NO_LEG)]),
    ];
    let timetable = Timetable { stations: 4, trains, min_wait_minutes: 5, max_wait_minutes: 180, ..plain() };
    assert!(differences(&timetable, 1).is_empty());
    for horizon in [Horizon::FourWeeks, Horizon::WholeTimetable] {
        let table = timetable.table(horizon, &timetable.columns());
        let mut scratch = Scratch::new(&table, 1);
        run(&table, &mut scratch, timetable.query(1, None));
        assert_eq!(scratch.path(3, 1).map(|path| path.minutes), Some(150), "{horizon:?}");
    }
}

/// Train 0 leaves its start at 56:00, two days after its service day, and reaches station 1 at 58:00: 10:00 of the day
/// two on, when train 1 of that day leaves it at 11:00.
#[test]
fn an_arrival_past_fifty_hours_catches_a_train_two_service_days_on() {
    let trains = vec![
        daily(&[(0, NO_LEG, 201_600), (1, 208_800, NO_LEG)]),
        daily(&[(1, NO_LEG, 39_600), (2, 43_200, NO_LEG)]),
    ];
    let timetable = Timetable { stations: 3, trains, min_wait_minutes: 5, max_wait_minutes: 180, ..plain() };
    assert!(differences(&timetable, 1).is_empty());
    assert!(fastest(&reaching(&timetable, 1)[1][2]).is_some());
}

/// Train 0 (20:00 to 22:00) catches train 1's next run at 01:00, though train 1's own run of the evening, on board
/// since 21:00, ends there at 23:00.
#[test]
fn a_trains_next_run_is_caught_from_another_train_though_its_last_run_arrives_later() {
    let trains = vec![
        daily(&[(0, NO_LEG, 72_000), (1, 79_200, NO_LEG)]),
        daily(&[(1, NO_LEG, 3_600), (2, 10_800, 10_800), (0, 75_000, 75_600), (1, 82_800, NO_LEG)]),
    ];
    let timetable = Timetable { stations: 3, trains, min_wait_minutes: 5, max_wait_minutes: 180, ..plain() };
    assert!(differences(&timetable, 1).is_empty());
}

/// Train 2 calls at station 2 three times, and a ride from station 1 ends at the first, as the train leaves there
/// rarely. At the second call its own arrival from then is the latest started; its run of the day before, boarded at
/// station 4 and there at 24:30, is another train, the only one to change from.
#[test]
fn a_trains_next_run_is_boarded_where_its_own_arrival_is_the_later_started() {
    let mut twice = daily(&[(1, NO_LEG, 1_200), (2, 1_800, 1_860), (3, 2_400, 2_460), (2, 3_000, 3_600),
                            (4, 36_000, 36_000), (2, 88_200, NO_LEG)]);
    twice.stops[1].regular = false;
    // The call at station 5 comes after the second one at station 2
    twice.stops.insert(4, Stop { station: 5, arrival: 7_200, departure: 7_200, ..twice.stops[0].clone() });
    let trains = vec![
        daily(&[(0, NO_LEG, 0), (4, 35_400, NO_LEG)]),
        daily(&[(0, NO_LEG, 0), (1, 600, NO_LEG)]),
        twice,
    ];
    let timetable = Timetable { stations: 6, trains, min_wait_minutes: 5, max_wait_minutes: 180, ..plain() };
    assert_eq!(fastest(&reaching(&timetable, 2)[2][5]), Some(1_560));
    assert!(differences(&timetable, 1).is_empty());
}

/// A train that calls at station 1 twice, with a departure in between that runs too rarely to be ridden: the ride to
/// station 1 can't go on with it, and changing onto it there is no change.
#[test]
fn a_train_met_again_on_the_same_day_hides_no_later_way() {
    let clock = |hours: i32, minutes: i32| (hours * 60 + minutes) * 60;
    let call = |station, hours, minutes| (station, clock(hours, minutes), clock(hours, minutes));
    let mut first = daily(&[(0, NO_LEG, clock(10, 0)), call(1, 10, 10), call(2, 10, 20), call(1, 10, 31),
                            (3, clock(10, 50), NO_LEG)]);
    first.stops[2].regular = false;
    let trains = vec![
        first,
        daily(&[(1, NO_LEG, clock(11, 0)), (4, clock(11, 10), NO_LEG)]),
        daily(&[(4, NO_LEG, clock(11, 30)), (3, clock(11, 50), NO_LEG)]),
    ];
    let timetable = Timetable { stations: 5, trains, min_wait_minutes: 0, max_wait_minutes: 180, ..plain() };
    assert!(differences(&timetable, 1).is_empty());
    let table = timetable.table(Horizon::FourWeeks, &timetable.columns());
    let mut scratch = Scratch::new(&table, 1);
    for limit in [None, Some(300)] {
        run(&table, &mut scratch, timetable.query(2, limit));
        assert_eq!(scratch.path(3, 2).map(|path| (path.transfers, path.minutes)), Some((2, 110)), "{limit:?}");
    }
}

/// Three chains of three trains each, changed between in the shortest wait: 10 + 5 + 10 + 5 + 10 minutes. The bounds of
/// a limit leave none of it over.
#[test]
fn a_journey_that_takes_the_limit_to_the_minute_is_found() {
    let trains = (0..9).map(|index| {
        let (chain, ride) = (index % 3, index / 3);
        let (from, to) = (if ride == 0 { 0 } else { index - 2 }, 3 * ride + chain + 1);
        let departure = 15 * 60 * ride as i32;
        daily(&[(from, NO_LEG, departure), (to, departure + 600, NO_LEG)])
    }).collect();
    let timetable = Timetable { stations: 10, trains, min_wait_minutes: 5, max_wait_minutes: 180, ..plain() };
    let table = timetable.table(Horizon::FourWeeks, &timetable.columns());
    let mut scratch = Scratch::new(&table, 1);
    for (limit, is_found) in [(39, false), (40, true)] {
        run(&table, &mut scratch, timetable.query(2, Some(limit)));
        assert!((7..10).all(|station| scratch.path(station, 2).is_some() == is_found), "within {limit} minutes");
    }
}

/// The last train runs on even days only. On those the 08:00 is the faster way to it than the 06:00; the 09:00, faster
/// still, runs on odd days. Before, the two together took the middle train's days from the 08:00.
#[test]
fn a_faster_train_on_other_days_does_not_cut_off_the_fastest_of_the_day() {
    let on = |train: Train, odd: i32| {
        Train { days: Some((TODAY..TODAY + HORIZON_DAYS).filter(|day| day % 2 == odd).collect()), ..train }
    };
    let hour = 3_600;
    let trains = vec![
        on(daily(&[(0, NO_LEG, 6 * hour), (1, 10 * hour, NO_LEG)]), 0),
        on(daily(&[(0, NO_LEG, 9 * hour), (1, 11 * hour, NO_LEG)]), 1),
        on(daily(&[(0, NO_LEG, 8 * hour), (2, 12 * hour, NO_LEG)]), 0),
        daily(&[(1, NO_LEG, 12 * hour), (2, 13 * hour, 13 * hour), (3, 14 * hour, NO_LEG)]),
        on(daily(&[(3, NO_LEG, 15 * hour), (4, 16 * hour, NO_LEG)]), 0),
    ];
    let timetable = Timetable { stations: 5, trains, min_wait_minutes: 5, max_wait_minutes: 180, ..plain() };
    let table = timetable.table(Horizon::FourWeeks, &timetable.columns());
    let mut scratch = Scratch::new(&table, 1);
    for limit in [None, Some(9 * 60)] {
        run(&table, &mut scratch, timetable.query(2, limit));
        assert_eq!(scratch.path(4, 2).map(|path| path.minutes), Some(8 * 60), "within {limit:?}");
    }
}

/// The searches of [`digest`]: a list of its own, so that its output stays comparable.
pub(super) const DIGEST_SEARCHES: [(usize, Option<i32>); 10] = [
    (MAX_TRANSFERS, None), (0, None), (1, None), (2, None), (3, None), (5, None), (MAX_TRANSFERS, Some(60)),
    (3, Some(180)), (MAX_TRANSFERS, Some(600)), (0, Some(90)),
];
const TIMETABLES_PER_HASH: u64 = 1_000;

/// A station's answer as the server reads it, with the round that reported it.
#[derive(PartialEq, Eq, Debug)]
struct Answer {
    round: u32,
    station: u32,
    transfers: u8,
    minutes: u16,
    estimated: bool,
    // Per ride from the last one back: the trip and its events where it is boarded and left
    rides: Vec<(u32, usize, usize)>,
    // The same as stations and seconds: stays the same where only another twin train is taken
    calls: Vec<(i32, i32, i32, i32)>,
}

fn answer(columns: &Columns, table: &Table, scratch: &Scratch, round: u32, station: usize,
          max_transfers: usize) -> Option<Answer> {
    let path = scratch.path(station, max_transfers)?;
    let (mut rides, mut calls) = (Vec::new(), Vec::new());
    for (ride, left_at) in scratch.rides_back(path) {
        let (board, alight) =
            (table.departures.place(ride.departure as usize), table.arrivals.place(left_at as usize));
        let (from, to) = (table.event(board), table.event(alight));
        rides.push((table.trip_id[trip_of(board)], from, to));
        let call = |stations: &[i32], times: &[i32], event| (stations[event], times[event]);
        let (boarded, left) = (call(&columns.ev_station, &columns.ev_dep_sec, from),
                               call(&columns.ev_station, &columns.ev_arr_sec, to));
        calls.push((boarded.0, boarded.1, left.0, left.1));
    }
    let estimated = scratch.is_estimated(table, path);
    let (transfers, minutes) = (path.transfers, path.minutes);
    Some(Answer { round, station: station as u32, transfers, minutes, estimated, rides, calls })
}

/// Everything a search reports: round by round, and then each station's path as it ends.
fn answers(columns: &Columns, table: &Table, scratch: &mut Scratch, query: Query) -> Vec<Answer> {
    let mut rounds = Rounds::new(query);
    let (mut answers, mut round) = (Vec::new(), 0);
    while let Some(found) = rounds.next(table, scratch) {
        for station in found {
            let answer = answer(columns, table, scratch, round, station as usize, query.max_transfers);
            answers.push(answer.expect("a path to a reported station"));
        }
        round += 1;
    }
    answers.extend((0..columns.station_count)
        .filter_map(|station| answer(columns, table, scratch, round, station, query.max_transfers)));
    answers
}

/// Feeds the answers of every query, in both modes and horizons, into the two hashes: by rides and by calls.
/// If asked for, four threads must answer as one does.
fn feed(columns: &Columns, today: i32, queries: &[Query], several: bool, hashes: &mut [DefaultHasher; 2]) {
    let table = |mode, horizon| build(&ColumnsSource::new(columns), today, mode, horizon).unwrap();
    feed_built(columns, table, queries, several, hashes);
}

/// As [`feed`], with the timetables built by the caller.
pub(super) fn feed_built(columns: &Columns, build_table: impl Fn(Mode, Horizon) -> Table, queries: &[Query],
                         several: bool, hashes: &mut [DefaultHasher; 2]) {
    for mode in [Mode::Live, Mode::Theoretical] {
        for horizon in [Horizon::FourWeeks, Horizon::WholeTimetable] {
            let table = build_table(mode, horizon);
            let mut one = Scratch::new(&table, 1);
            let mut four = several.then(|| Scratch::new(&table, 4));
            for &query in queries {
                let found = answers(columns, &table, &mut one, query);
                if let Some(four) = &mut four {
                    assert_eq!(found, answers(columns, &table, four, query), "1 and 4 threads differ");
                }
                found.len().hash(&mut hashes[0]);
                found.len().hash(&mut hashes[1]);
                for Answer { round, station, transfers, minutes, estimated, rides, calls } in found {
                    let common = (round, station, transfers, minutes, estimated);
                    (common, rides).hash(&mut hashes[0]);
                    (common, calls).hash(&mut hashes[1]);
                }
            }
        }
    }
}

/// The oracle's timetables, some trains of which are estimated and some stops of which have no departure, drawn from
/// numbers of its own.
fn feed_small(block: u64, hashes: &mut [DefaultHasher; 2]) {
    let mut numbers = Random((block + 1).wrapping_mul(0x9E37_79B9_7F4A_7C15));
    for index in 0..TIMETABLES_PER_HASH {
        let timetable = random_timetable(&mut numbers);
        let mut columns = timetable.columns();
        for quality in &mut columns.trip_quality {
            if *quality == 0 && numbers.below(8) == 0 {
                *quality = 1;
            }
        }
        for departure in &mut columns.ev_dep_sec {
            if numbers.below(40) == 0 {
                *departure = NO_LEG;
            }
        }
        let queries = DIGEST_SEARCHES.map(|(max_transfers, limit)| timetable.query(max_transfers, limit));
        // Waking threads for timetables this small takes most of the time
        feed(&columns, TODAY, &queries, index % 20 == 0, hashes);
    }
}

/// Large timetables: thousands of trips, or trips of more than 64 stops; some estimated and some with gaps.
fn feed_large(seed: u64, hashes: &mut [DefaultHasher; 2]) {
    let mut columns = if seed % 2 == 0 { columns(seed) } else { long_columns(seed, 250, 12 * STOPS_PER_TRIP + 30) };
    let mut numbers = Random(seed + 5_000);
    for quality in &mut columns.trip_quality {
        *quality = [0, 0, 0, 0, 0, 1, 2, 0b100][numbers.below(8) as usize];
    }
    for departure in &mut columns.ev_dep_sec {
        if numbers.below(200) == 0 {
            *departure = NO_LEG;
        }
    }
    let queries: Vec<Query> = [0, 37, 150]
        .into_iter()
        .flat_map(|start| [(0, 180), (5, 60)].into_iter().flat_map(move |(min_wait_minutes, max_wait_minutes)| {
            DIGEST_SEARCHES.into_iter().map(move |(max_transfers, limit)| Query {
                start,
                min_wait_minutes,
                max_wait_minutes,
                max_transfers,
                max_journey_minutes: limit.map(|limit| if limit > 500 { 2_000 } else { limit * 4 }),
            })
        }))
        .collect();
    feed(&columns, LARGE_TODAY, &queries, true, hashes);
}

/// Not a check but a record of every answer, to compare an engine with another: run on both, the lines must be equal.
/// The first hash of a line covers the trains ridden, the second only their stations and times.
#[test]
#[ignore = "comparison: cargo test --release -- --ignored --nocapture search::oracle::digest"]
fn digest() {
    let number = |name: &str, default: u64| std::env::var(name).map_or(default, |value| value.parse().unwrap());
    let (blocks, large) = (number("DIGEST_BLOCKS", 24), number("DIGEST_LARGE", 24));
    print_lines((blocks + large) as usize, |job| {
        let job = job as u64;
        let mut hashes = [DefaultHasher::new(), DefaultHasher::new()];
        let name = if job < blocks {
            feed_small(job, &mut hashes);
            format!("small {job}")
        } else {
            feed_large(job - blocks, &mut hashes);
            format!("large {}", job - blocks)
        };
        let [rides, calls] = hashes.map(|hash| hash.finish());
        format!("{name}: {rides:016x} {calls:016x}")
    });
}

/// From station 0 to 1 overnight or early, then on to station 2 with a fast train that runs on some days only, or a
/// slower daily one. Answers the minutes shown for station 2.
fn minutes_shown_after_a_change(fast: &[Train], slow: (i32, i32)) -> i64 {
    let mut trains = vec![daily(&[(0, NO_LEG, 0), (1, 3_600, NO_LEG)]), daily(&[(1, NO_LEG, slow.0),
                                                                                (2, slow.1, NO_LEG)])];
    trains.extend_from_slice(fast);
    let timetable = Timetable { stations: 5, trains, min_wait_minutes: 5, ..plain() };
    assert!(differences(&timetable, 1).is_empty());
    let table = timetable.table(Horizon::FourWeeks, &timetable.columns());
    let mut scratch = Scratch::new(&table, 1);
    run(&table, &mut scratch, timetable.query(1, None));
    i64::from(scratch.path(2, 1).expect("a path").minutes)
}

/// The train on these days, counted from today.
fn on_days(train: Train, days: std::ops::Range<i32>) -> Train {
    Train { days: Some(days.map(|day| TODAY + day).collect()), ..train }
}

#[test]
fn a_faster_journey_after_a_change_is_shown_from_half_the_slower_ones_days_on() {
    let fast = daily(&[(1, NO_LEG, 7_200), (2, 7_800, NO_LEG)]);
    let slow = (7_200, 9_000);
    assert_eq!(minutes_shown_after_a_change(&[on_days(fast.clone(), 0..13)], slow), 150);
    assert_eq!(minutes_shown_after_a_change(&[on_days(fast.clone(), 0..14)], slow), 130);
    // Its days are those of every train at the same times
    let twins = [on_days(fast.clone(), 0..7), on_days(fast, 7..14)];
    assert_eq!(minutes_shown_after_a_change(&twins, slow), 130);
    // A train that has no leg somewhere between the two stops is none of them
    let broken = daily(&[(1, NO_LEG, 7_200), (3, 7_300, NO_LEG), (4, 7_400, 7_400), (2, 7_800, NO_LEG)]);
    let broken = [twins[0].clone(), on_days(broken, 7..14)];
    assert_eq!(minutes_shown_after_a_change(&broken, slow), 150);
}

#[test]
fn the_days_of_a_later_train_of_the_service_day_before_count_for_the_day_after() {
    // 25:30 of the day before is 01:30, half an hour after the arrival
    let fast = daily(&[(1, NO_LEG, 91_800), (2, 92_400, NO_LEG)]);
    let slow = (5_400, 7_200);
    // Not in the night in which the clocks change, 23 days after TODAY: 14 days are left of the 15, then 13 of the 14
    assert_eq!(minutes_shown_after_a_change(&[on_days(fast.clone(), 12..27)], slow), 100);
    assert_eq!(minutes_shown_after_a_change(&[on_days(fast, 13..27)], slow), 120);
}

/// Train 0 reaches station 1 at 09:00, where a change takes 15 minutes, and 45 onto a departure with check-in: too soon
/// for the 09:10 to station 2 and for the 09:30 with check-in to station 3, not for the 09:50 or for the 09:30 without
/// check-in to station 4.
#[test]
fn a_change_takes_the_stations_minutes_and_onto_check_in_the_longer_ones() {
    let clock = |hours: i32, minutes: i32| (hours * 60 + minutes) * 60;
    let onward = |departs, to, arrives| daily(&[(1, NO_LEG, departs), (to, arrives, NO_LEG)]);
    let mut trains = vec![
        daily(&[(0, NO_LEG, clock(8, 0)), (1, clock(9, 0), NO_LEG)]),
        onward(clock(9, 10), 2, clock(10, 0)),
        onward(clock(9, 30), 3, clock(10, 0)),
        onward(clock(9, 50), 3, clock(10, 30)),
        onward(clock(9, 30), 4, clock(10, 0)),
    ];
    for train in &mut trains[2..4] {
        train.stops[0].check_in = true;
    }
    let timetable = Timetable { stations: 5, trains, change_minutes: vec![0, 15, 0, 0, 0],
                                check_in_minutes: vec![0, 45, 0, 0, 0], ..plain() };
    assert!(differences(&timetable, 1).is_empty());
    for horizon in [Horizon::FourWeeks, Horizon::WholeTimetable] {
        let table = timetable.table(horizon, &timetable.columns());
        let mut scratch = Scratch::new(&table, 1);
        run(&table, &mut scratch, timetable.query(1, None));
        assert_eq!(scratch.path(2, 1).map(|path| path.minutes), None, "{horizon:?}");
        assert_eq!(scratch.path(3, 1).map(|path| path.minutes), Some(150), "{horizon:?}");
        assert_eq!(scratch.path(4, 1).map(|path| path.minutes), Some(120), "{horizon:?}");
    }
}
