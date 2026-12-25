//! The search checked against a search too simple to be wrong ([`fastest`]): real dates and real seconds, every train
//! of every day on its own, no masks, no windows, no pruning. Random small timetables run through both; where they
//! differ beyond what docs/architecture/search.md allows, the timetable is cut down to the smallest that still
//! differs and printed.
//!
//! It searches the live trains over 4 weeks on one thread. Which of a station's candidates is shown (the regular
//! journey, B26) it doesn't check: the backend's `ReachabilityServiceTest` and `SearchSnapshotTest` do.

use std::sync::Arc;

use super::random::Random;
use super::*;
use crate::days::{DayPatterns, ServiceDays};
use crate::store::Parts;
use crate::time::NO_LEG;

pub const TODAY: i32 = 20_000;
const HORIZON_DAYS: i32 = 28;
const DAY: i64 = 86_400;

#[derive(Clone, Debug)]
pub struct Stop {
    pub station: usize,
    arrival: i32,
    departure: i32,
    /// Its departure time runs on enough days to ride on (`RareTrainFilter`)
    regular: bool,
    /// Whether passengers may get on and off there
    may_board: bool,
    may_alight: bool,
}

/// A train with the epoch days it runs on; None for a feed without calendar, whose trains run every day.
#[derive(Clone, Debug)]
pub struct Train {
    pub stops: Vec<Stop>,
    pub days: Option<Vec<i32>>,
    live: bool,
}

impl Train {
    fn runs_on(&self, day: i32) -> bool {
        self.days.as_ref().is_none_or(|days| days.contains(&day))
    }
}

#[derive(Clone, Debug)]
pub struct Timetable {
    pub stations: usize,
    pub trains: Vec<Train>,
    pub start: usize,
    pub min_wait_minutes: i32,
    pub max_wait_minutes: i32,
}

impl Timetable {
    fn store(&self) -> Store {
        Store::new(self.parts()).unwrap()
    }

    pub fn parts(&self) -> Parts {
        let patterns = self.trains.iter().map(|train| match &train.days {
            None => ServiceDays::every_day(),
            Some(days) => days.iter().fold(ServiceDays::new(0, Vec::new()), |all, &day| {
                all.union(&ServiceDays::new(day.div_euclid(64), vec![1 << day.rem_euclid(64)]))
            }),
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
        Parts {
            station_count: self.stations,
            trip_first_event,
            ev_station: stops().map(|stop| stop.station as i32).collect(),
            ev_dep_sec: stops().map(|stop| stop.departure).collect(),
            ev_arr_sec: stops().map(|stop| stop.arrival).collect(),
            no_boarding: bits(|stop| !stop.may_board),
            no_alighting: bits(|stop| !stop.may_alight),
            day_patterns: DayPatterns::new(patterns.collect()),
            trip_day_pattern: (0..self.trains.len() as i32).collect(),
            trip_quality: self.trains.iter().map(|train| if train.live { 0 } else { 0b100 }).collect(),
            regular_departure: bits(|stop| stop.regular),
        }
    }
}

/// The minutes between two times as a clock without seconds shows them.
fn clock_minutes(from: i64, to: i64) -> i64 {
    to.div_euclid(60) - from.div_euclid(60)
}

/// Where a train of one date is: seconds since the epoch at each stop, and the latest departure from the start of a
/// journey that is on board when it arrives there.
struct Run {
    train: usize,
    day: i32,
    started: Vec<Option<i64>>,
}

/// Which changes the simple search makes.
#[derive(Clone, Copy, PartialEq, Debug)]
pub struct Changes {
    /// Whichever train leaves within the wait, as trains run; else only trains whose service day is the earlier
    /// one's or the next, as the contract words it
    pub any_day: bool,
    /// Also from a train onto itself: at a later visit of a loop, or on the next day
    pub onto_itself: bool,
}

/// Per number of changes and station, the fastest minutes with at most that many changes.
pub fn fastest(timetable: &Timetable, changes: Changes, max_changes: usize) -> Vec<Vec<Option<i64>>> {
    let trains = &timetable.trains;
    let mut runs: Vec<Run> = Vec::new();
    for (train, _) in trains.iter().enumerate().filter(|(_, train)| train.live) {
        for day in (TODAY..TODAY + HORIZON_DAYS).filter(|&day| trains[train].runs_on(day)) {
            runs.push(Run { train, day, started: vec![None; trains[train].stops.len()] });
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
    for round in 0..=max_changes {
        // The journeys that reach each station so far: arrival, latest start, service day
        let mut arrivals: Vec<Vec<(i64, i64, i32, usize)>> = vec![Vec::new(); timetable.stations];
        for run in &runs {
            for (stop, call) in trains[run.train].stops.iter().enumerate().skip(1) {
                let ends_here = call.may_alight && call.station != timetable.start;
                if let Some(started) = run.started[stop].filter(|_| ends_here) {
                    arrivals[call.station].push((at(run, call.arrival), started, run.day, run.train));
                }
            }
        }
        for station in 0..timetable.stations {
            arrivals[station].sort_unstable();
            for &(index, stop) in &boardings[station] {
                let (train, day) = (&trains[runs[index].train], runs[index].day);
                let departure = at(&runs[index], train.stops[stop].departure);
                let started = if round == 0 {
                    Some(departure).filter(|_| station == timetable.start)
                } else {
                    let from = departure - i64::from(timetable.max_wait_minutes) * 60;
                    let to = departure - i64::from(timetable.min_wait_minutes) * 60;
                    let first = arrivals[station].partition_point(|&(arrival, ..)| arrival < from);
                    arrivals[station][first..]
                        .iter()
                        .take_while(|&&(arrival, ..)| arrival <= to)
                        .filter(|&&(_, _, arrival_day, from_train)| {
                            (changes.any_day || (0..=1).contains(&(day - arrival_day)))
                                && (changes.onto_itself || from_train != runs[index].train)
                        })
                        .map(|&(_, started, _, _)| started)
                        .max()
                };
                let Some(started) = started else { continue };
                for next in stop + 1..train.stops.len() {
                    if train.stops[next - 1].departure == NO_LEG || !train.stops[next - 1].regular {
                        break;
                    }
                    let there = &mut runs[index].started[next];
                    *there = Some(there.map_or(started, |other| other.max(started)));
                }
            }
        }
        let mut minutes: Vec<Option<i64>> = vec![None; timetable.stations];
        for run in &runs {
            for (stop, call) in trains[run.train].stops.iter().enumerate().skip(1) {
                let ends_here = call.may_alight && call.station != timetable.start;
                if let Some(started) = run.started[stop].filter(|_| ends_here) {
                    let journey = clock_minutes(started, at(run, call.arrival));
                    let shortest = &mut minutes[call.station];
                    *shortest = Some(shortest.map_or(journey, |other| other.min(journey)));
                }
            }
        }
        found.push(minutes);
    }
    found
}

#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug, PartialOrd, Ord)]
enum Fault {
    /// The search misses a station it can reach
    Lost,
    /// It finds one no train reaches
    Phantom,
    /// Its fastest journey is slower than the fastest there is
    Slower,
    /// Its fastest journey is faster than any there is
    TooFast,
    /// A shown path is no journey: trains, waits or minutes don't fit
    BrokenPath,
    /// A shown path's days are not those on which all its trains run
    WrongDays,
    /// The fastest path shown is more than 30 minutes slower than the fastest there is
    NotShown,
}

#[derive(Clone, Copy, Debug)]
struct Difference {
    fault: Fault,
    changes: usize,
    station: usize,
    engine: i64,
    oracle: i64,
}

fn differences(timetable: &Timetable, allowed: Changes, max_changes: usize) -> Vec<Difference> {
    let oracle = fastest(timetable, allowed, max_changes);
    let store = Arc::new(timetable.store());
    let masks = store.day_patterns.horizon_masks(Horizon::FourWeeks, TODAY).into();
    let mut search = RoundSearch::start(Arc::clone(&store), masks, Scratch::new(&store), Some(timetable.start),
                                        max_changes, timetable.min_wait_minutes, timetable.max_wait_minutes,
                                        Mode::Live, Horizon::FourWeeks, TODAY)
        .unwrap();
    let mut differences = Vec::new();
    for (changes, oracle) in oracle.iter().enumerate() {
        search.next_round(|_| {});
        for (station, &shortest) in oracle.iter().enumerate().filter(|&(station, _)| station != timetable.start) {
            let engine = Some(search.scratch.candidates.fastest_before(station))
                .filter(|&minutes| minutes != i32::MAX)
                .map(i64::from);
            let fault = match (engine, shortest) {
                (None, Some(_)) => Fault::Lost,
                (Some(_), None) => Fault::Phantom,
                (Some(engine), Some(shortest)) if engine > shortest => Fault::Slower,
                (Some(engine), Some(shortest)) if engine < shortest => Fault::TooFast,
                _ => continue,
            };
            differences.push(Difference {
                fault,
                changes,
                station,
                engine: engine.unwrap_or(-1),
                oracle: shortest.unwrap_or(-1),
            });
        }
    }
    let result = search.result();
    // Per number of changes and station, the minutes of the path shown
    let mut shown = vec![vec![None; timetable.stations]; oracle.len()];
    result.for_each_station(|station, paths| {
        let Some(station) = station else { return };
        for path in paths {
            let changes = path.transfers as usize;
            let rides = result.rides(Some(station), path.transfers).unwrap();
            let minutes = i64::from(path.duration_minutes);
            shown[changes][station] = Some(minutes);
            let mut add = |fault, engine, oracle| {
                differences.push(Difference { fault, changes, station, engine, oracle });
            };
            let taken: Vec<Taken> = rides.iter().map(|ride| {
                let stop = |event: usize| event - store.first_event(ride.trip);
                Taken { train: ride.trip, board: stop(ride.board_event), alight: stop(ride.alight_event) }
            }).collect();
            match journey(timetable, &taken, station) {
                Ok((length, days)) => {
                    if length != minutes {
                        add(Fault::BrokenPath, minutes, length);
                    }
                    let shown_days = result.running_days(&rides);
                    let shown_days: Vec<i32> = if shown_days.is_every_day() {
                        (TODAY..TODAY + HORIZON_DAYS).collect()
                    } else {
                        shown_days.epoch_days().collect()
                    };
                    if shown_days != days || days.is_empty() {
                        add(Fault::WrongDays, shown_days.len() as i64, days.len() as i64);
                    }
                }
                Err(_) => add(Fault::BrokenPath, minutes, -1),
            }
        }
    });
    for (changes, oracle) in oracle.iter().enumerate() {
        for (station, &shortest) in oracle.iter().enumerate() {
            let Some(shortest) = shortest else { continue };
            let engine = shown[..=changes].iter().filter_map(|round| round[station]).min();
            let fault = match engine {
                None => Fault::Lost,
                Some(minutes) if minutes > shortest + 30 => Fault::NotShown,
                _ => continue,
            };
            differences.push(Difference { fault, changes, station, engine: engine.unwrap_or(-1), oracle: shortest });
        }
    }
    differences
}

/// A ride as a train and the stops where it is boarded and left.
#[derive(Clone, Copy, Debug)]
pub struct Taken {
    pub train: usize,
    pub board: usize,
    pub alight: usize,
}

/// A path's minutes and the days it runs on, worked out from the timetable alone; an error if it is no journey.
pub fn journey(timetable: &Timetable, rides: &[Taken], station: usize) -> Result<(i64, Vec<i32>), String> {
    let mut at = timetable.start;
    let mut day_shift = 0;
    let mut arrived: Option<i64> = None;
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
        let departure = i64::from(board.departure);
        if let Some(arrived) = arrived {
            let waits = |shift: i32| departure + i64::from(shift) * DAY - arrived;
            let fits = |shift: &i32| {
                waits(*shift) >= i64::from(timetable.min_wait_minutes) * 60
                    && waits(*shift) <= i64::from(timetable.max_wait_minutes) * 60
            };
            day_shift = (day_shift - 3..=day_shift + 3).find(fits).ok_or("No wait within the limits")?;
            minutes += clock_minutes(arrived, departure + i64::from(day_shift) * DAY);
        }
        minutes += clock_minutes(i64::from(board.departure), i64::from(alight.arrival));
        arrived = Some(i64::from(alight.arrival) + i64::from(day_shift) * DAY);
        at = alight.station;
        legs.push((board, alight, day_shift));
    }
    if at != station {
        return Err(format!("Ends at {at}"));
    }
    let days = (TODAY..TODAY + HORIZON_DAYS)
        .filter(|day| legs.iter().all(|&(board, alight, shift)| runs(timetable, board, alight, day + shift)))
        .collect();
    Ok((minutes, days))
}

/// Whether a live train leaves the board stop's station when it does and is then at the alight stop's when it is, and
/// passengers may get on and off there.
fn runs(timetable: &Timetable, board: &Stop, alight: &Stop, day: i32) -> bool {
    timetable.trains.iter().filter(|train| train.live && train.runs_on(day)).any(|train| {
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
                train.stops[stop + 1..]
                    .iter()
                    .find(|later| later.station == alight.station)
                    .is_some_and(|later| later.arrival == alight.arrival && later.may_alight)
            })
    })
}

pub fn random_days(random: &mut Random) -> Option<Vec<i32>> {
    let horizon = TODAY..TODAY + HORIZON_DAYS + 2;
    match random.below(8) {
        // Without calendar only in the survey: after a wait past midnight such a journey shows a day before today
        0 if std::env::var("ORACLE_EVERY_DAY").is_ok() => None,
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

/// `latest_start_hours` above 24 gives trains that leave after midnight of their service day, as GTFS writes them.
/// Half of the timetables run on whole minutes, the others on half ones, as Czechia and Poland publish theirs.
pub fn random_timetable(random: &mut Random, latest_start_hours: u64) -> Timetable {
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
        let mut seconds = 60 * random.below(latest_start_hours * 60) as i32 + half_minute(random);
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
            });
            seconds += 60 * (1 + random.below(slowest_hop) as i32) + half_minute(random);
        }
        trains.push(Train { stops, days: random_days(random), live: random.below(12) != 0 });
    }
    let (min_wait_minutes, max_wait_minutes) =
        [(0, 180), (5, 180), (0, 360), (30, 60), (5, 30)][random.below(5) as usize];
    let start = trains[0].stops[0].station;
    Timetable { stations, trains, start, min_wait_minutes, max_wait_minutes }
}

/// Leaves out trains, stops and days as long as the fault stays.
pub fn smallest(timetable: &Timetable, still_wrong: &dyn Fn(&Timetable) -> bool) -> Timetable {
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
            let days = smallest.trains[train].days.clone().unwrap_or((TODAY..TODAY + HORIZON_DAYS).collect());
            if smallest.trains[train].days.is_none() || days.len() > 1 {
                let half = days.len() / 2;
                for fewer in [&days[..half], &days[half..]] {
                    let mut without = smallest.clone();
                    without.trains[train].days = Some(fewer.to_vec());
                    smaller.push(without);
                }
            }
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

pub fn print(timetable: &Timetable) -> String {
    let mut text = format!("start {}, wait {}-{} min\n", timetable.start, timetable.min_wait_minutes,
                           timetable.max_wait_minutes);
    for train in &timetable.trains {
        let days = train.days.as_ref().map(|days| days.iter().map(|day| day - TODAY).collect::<Vec<_>>());
        text.push_str(&format!("  {} days {days:?}:", if train.live { "live" } else { "theoretical" }));
        for stop in &train.stops {
            text.push_str(&format!("  {} {}/{}{}{}{}", stop.station, clock(stop.arrival), clock(stop.departure),
                                   if stop.regular { "" } else { "(rare)" },
                                   if stop.may_board { "" } else { "(no boarding)" },
                                   if stop.may_alight { "" } else { "(no leaving)" }));
        }
        text.push('\n');
    }
    text
}

/// The smallest timetable that still has the fault, with one of its differences.
fn example(timetable: &Timetable, allowed: Changes, fault: Fault) -> String {
    let faulty = |timetable: &Timetable| {
        differences(timetable, allowed, MAX_TRANSFERS).into_iter().find(|difference| difference.fault == fault)
    };
    let smallest = smallest(timetable, &|timetable| faulty(timetable).is_some());
    let Difference { changes, station, engine, oracle, .. } = faulty(&smallest).unwrap();
    let unit = if fault == Fault::WrongDays { "days" } else { "min" };
    format!("{fault:?}: station {station} with {changes} changes, the search has {engine} {unit}, the simple search \
             {oracle} (-1: none)\n{}", print(&smallest))
}

const TIMETABLES: usize = 1_000;
const SEED: u64 = 7;
/// Slower than the fastest is allowed where the per-trip pruning keeps a day that a slower ride covers (search.md).
/// Raise it only if every example shows that case
const MAX_SLOWER_TIMETABLES: usize = 4;

#[test]
fn random_timetables_give_what_a_search_without_shortcuts_finds() {
    let mut random = Random(SEED);
    let allowed = Changes { any_day: false, onto_itself: false };
    let mut slower = Vec::new();
    for _ in 0..TIMETABLES {
        let timetable = random_timetable(&mut random, 24);
        let found = differences(&timetable, allowed, MAX_TRANSFERS);
        // A slower journey can put the shown one over the 30 minutes too
        let known = |fault| matches!(fault, Fault::Slower | Fault::NotShown);
        if let Some(wrong) = found.iter().find(|difference| !known(difference.fault)) {
            panic!("{}", example(&timetable, allowed, wrong.fault));
        }
        if let Some(difference) = found.first() {
            slower.push((timetable, difference.fault));
        }
    }
    // One more than allowed, so at least one of them is a fault
    let examples = || {
        let first = slower.iter().take(MAX_SLOWER_TIMETABLES + 1);
        first.map(|(timetable, fault)| example(timetable, allowed, *fault)).collect::<Vec<_>>().join("\n")
    };
    assert!(slower.len() <= MAX_SLOWER_TIMETABLES, "{} timetables with a journey slower than the fastest, such as:\n{}",
            slower.len(), examples());
}

/// A train that runs every day, with its stops' stations, arrivals and departures.
fn daily(stops: &[(usize, i32, i32)]) -> Train {
    let stops = stops.iter().map(|&(station, arrival, departure)| {
        Stop { station, arrival, departure, regular: true, may_board: true, may_alight: true }
    });
    Train { stops: stops.collect(), days: Some((TODAY..TODAY + HORIZON_DAYS).collect()), live: true }
}

/// A train that left the evening before and calls at 25:10, reached at 01:00 of the next service day.
#[test]
#[ignore = "known fault: a change onto a train of the previous service day is not found"]
fn a_night_train_that_left_the_evening_before_is_caught_after_midnight() {
    let trains = vec![
        daily(&[(0, NO_LEG, 1_800), (1, 3_600, NO_LEG)]),
        daily(&[(2, NO_LEG, 79_200), (1, 90_000, 90_600), (3, 97_200, NO_LEG)]),
    ];
    let timetable = Timetable { stations: 4, trains, start: 0, min_wait_minutes: 5, max_wait_minutes: 180 };
    let found = differences(&timetable, Changes { any_day: true, onto_itself: false }, 1);
    assert!(found.is_empty(), "{found:?}");
}

/// Train 0 (20:00 to 22:00) catches train 1's next run at 01:00. Train 1's own run of the evening, on board since
/// 21:00, ends there at 23:00.
#[test]
#[ignore = "known fault: a train's own run of the day before hides the arrivals of others from its next run"]
fn a_trains_next_run_is_caught_from_another_train_though_its_last_run_arrives_later() {
    let trains = vec![
        daily(&[(0, NO_LEG, 72_000), (1, 79_200, NO_LEG)]),
        daily(&[(1, NO_LEG, 3_600), (2, 10_800, 10_800), (0, 75_000, 75_600), (1, 82_800, NO_LEG)]),
    ];
    let timetable = Timetable { stations: 3, trains, start: 0, min_wait_minutes: 5, max_wait_minutes: 180 };
    let found = differences(&timetable, Changes { any_day: false, onto_itself: false }, 1);
    assert!(found.is_empty(), "{found:?}");
}

/// Explores rather than checks: how often each fault turns up, with the smallest timetable of the first of each.
#[test]
#[ignore = "exploration: cargo test --release -- --ignored --nocapture survey"]
fn survey() {
    let number = |name: &str, default: u64| std::env::var(name).map_or(default, |value| value.parse().unwrap());
    let (count, seed, hours) = (number("ORACLE_COUNT", 20_000), number("ORACLE_SEED", 1), number("ORACLE_HOURS", 24));
    let allowed = Changes { any_day: number("ORACLE_ANY_DAY", 0) == 1, onto_itself: number("ORACLE_ITSELF", 0) == 1 };
    let mut random = Random(seed * 7_919);
    let mut seen: std::collections::BTreeMap<Fault, (u64, u64, i64)> = Default::default();
    let mut checked = 0u64;
    for _ in 0..count {
        let timetable = random_timetable(&mut random, hours);
        let differences = differences(&timetable, allowed, MAX_TRANSFERS);
        checked += (timetable.stations as u64 - 1) * (MAX_TRANSFERS as u64 + 1);
        let mut faults: Vec<Fault> = differences.iter().map(|difference| difference.fault).collect();
        faults.sort();
        faults.dedup();
        for fault in faults {
            let entry = seen.entry(fault).or_default();
            entry.0 += 1;
            let of_fault = || differences.iter().filter(|difference| difference.fault == fault);
            entry.1 += of_fault().count() as u64;
            entry.2 = entry.2.max(of_fault().map(|difference| difference.engine - difference.oracle).max().unwrap());
            if entry.0 <= number("ORACLE_SHOW", 2) {
                println!("{}", example(&timetable, allowed, fault));
            }
        }
    }
    println!("{count} timetables, {checked} station results; per fault: timetables, results, most minutes: {seen:?}");
}
