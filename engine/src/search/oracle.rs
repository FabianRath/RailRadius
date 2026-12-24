//! The search checked against a search too simple to be wrong ([`fastest`]): real dates and real seconds, every train
//! of every day on its own, no masks, no windows, no pruning. Random small timetables run through both; where they
//! differ beyond what docs/architecture/search.md allows, the timetable is cut down to the smallest that still
//! differs and printed.

use std::sync::Arc;

use super::random::Random;
use super::*;
use crate::days::{DayPatterns, ServiceDays};
use crate::store::{NO_LEG, Parts};

const TODAY: i32 = 20_000;
const HORIZON_DAYS: i32 = 28;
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
}

/// A train with the epoch days it runs on; None for a feed without calendar, whose trains run every day.
#[derive(Clone, Debug)]
struct Train {
    stops: Vec<Stop>,
    days: Option<Vec<i32>>,
    live: bool,
}

impl Train {
    fn runs_on(&self, day: i32) -> bool {
        self.days.as_ref().is_none_or(|days| days.contains(&day))
    }
}

#[derive(Clone, Debug)]
struct Timetable {
    stations: usize,
    trains: Vec<Train>,
    start: usize,
    min_wait_minutes: i32,
    max_wait_minutes: i32,
}

impl Timetable {
    fn store(&self) -> Store {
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
        Store::new(Parts {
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
        })
        .unwrap()
    }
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
struct Changes {
    /// Whichever train leaves within the wait, as trains run; else only trains whose service day is the earlier
    /// one's or the next, as the contract words it
    any_day: bool,
    /// Also from a train onto itself: at a later visit of a loop, or on the next day
    onto_itself: bool,
}

/// Per number of changes and station, the fastest minutes with at most that many changes.
fn fastest(timetable: &Timetable, changes: Changes, max_changes: usize) -> Vec<Vec<Option<i64>>> {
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
                    // As a clock without seconds shows the two
                    let journey = at(run, call.arrival).div_euclid(60) - started.div_euclid(60);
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
    /// A shown path is more than 30 minutes slower than the fastest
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
    differences_from(timetable, &fastest(timetable, allowed, max_changes), max_changes)
}

fn differences_from(timetable: &Timetable, oracle: &[Vec<Option<i64>>], max_changes: usize) -> Vec<Difference> {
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
    result.for_each_station(|station, paths| {
        let Some(station) = station else { return };
        for path in paths {
            let changes = path.transfers as usize;
            let rides = result.rides(Some(station), path.transfers).unwrap();
            let minutes = i64::from(path.duration_minutes);
            let mut add = |fault, engine, oracle| {
                differences.push(Difference { fault, changes, station, engine, oracle });
            };
            match journey(timetable, &store, &rides, station) {
                Ok((length, days)) => {
                    if length != minutes {
                        add(Fault::BrokenPath, minutes, length);
                    }
                    let shown = result.running_days(&rides);
                    let shown: Vec<i32> = if shown.is_every_day() {
                        (TODAY..TODAY + HORIZON_DAYS).collect()
                    } else {
                        shown.epoch_days().collect()
                    };
                    if shown != days || days.is_empty() {
                        add(Fault::WrongDays, shown.len() as i64, days.len() as i64);
                    }
                }
                Err(_) => add(Fault::BrokenPath, minutes, -1),
            }
            if oracle[changes][station].is_some_and(|shortest| minutes > shortest + 30) {
                add(Fault::NotShown, minutes, oracle[changes][station].unwrap());
            }
        }
    });
    differences
}

/// A path's minutes and the days it runs on, worked out from the timetable alone; an error if it is no journey.
fn journey(timetable: &Timetable, store: &Store, rides: &[Ride], station: usize) -> Result<(i64, Vec<i32>), String> {
    let call = |event: usize| {
        let trip = store.trip_of(event);
        (trip, &timetable.trains[trip].stops[event - store.first_event(trip)])
    };
    let mut at = timetable.start;
    let mut day_shift = 0;
    let mut arrived: Option<i64> = None;
    let mut minutes = 0;
    let mut legs = Vec::new();
    for ride in rides {
        let ((trip, board), (alight_trip, alight)) = (call(ride.board_event), call(ride.alight_event));
        if trip != ride.trip || alight_trip != trip || ride.board_event >= ride.alight_event || board.station != at {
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
            minutes += (departure + i64::from(day_shift) * DAY).div_euclid(60) - arrived.div_euclid(60);
        }
        minutes += i64::from(alight.arrival.div_euclid(60) - board.departure.div_euclid(60));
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

fn random_days(random: &mut Random) -> Option<Vec<i32>> {
    let horizon = TODAY..TODAY + HORIZON_DAYS + 2;
    match random.below(8) {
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
fn random_timetable(random: &mut Random, latest_start_hours: u64) -> Timetable {
    let stations = 4 + random.below(6) as usize;
    let mut trains: Vec<Train> = Vec::new();
    for _ in 0..4 + random.below(22) {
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
        let stop_count = 2 + random.below(5) as usize;
        let mut seconds = 60 * random.below(latest_start_hours * 60) as i32;
        let slowest_hop = if random.below(4) == 0 { 500 } else { 90 };
        let mut stops: Vec<Stop> = Vec::new();
        while stops.len() < stop_count {
            let station = random.below(stations as u64) as usize;
            if stops.last().is_some_and(|stop| stop.station == station) {
                continue;
            }
            let arrival = if stops.is_empty() { NO_LEG } else { seconds };
            seconds += 60 * random.below(8) as i32;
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
            seconds += 60 * (1 + random.below(slowest_hop) as i32);
        }
        trains.push(Train { stops, days: random_days(random), live: random.below(12) != 0 });
    }
    let (min_wait_minutes, max_wait_minutes) =
        [(0, 180), (5, 180), (0, 360), (30, 60), (5, 30)][random.below(5) as usize];
    let start = trains[0].stops[0].station;
    Timetable { stations, trains, start, min_wait_minutes, max_wait_minutes }
}

/// Leaves out trains, stops and days as long as the fault stays.
fn smallest(timetable: &Timetable, still_wrong: &dyn Fn(&Timetable) -> bool) -> Timetable {
    let mut smallest = timetable.clone();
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
    if seconds == NO_LEG { "-".to_string() } else { format!("{:02}:{:02}", seconds / 3600, seconds / 60 % 60) }
}

fn print(timetable: &Timetable) -> String {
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

const TIMETABLES: usize = 3_000;
const SEED: u64 = 1_402;
/// Slower than the fastest is allowed where the per-trip pruning keeps a day that a slower ride covers (search.md);
/// it happened in 1 of 12,000 timetables
const MAX_SLOWER_TIMETABLES: usize = 3;

#[test]
fn random_timetables_give_what_a_search_without_shortcuts_finds() {
    let mut random = Random(SEED);
    let allowed = Changes { any_day: false, onto_itself: false };
    let mut slower = 0;
    for _ in 0..TIMETABLES {
        let timetable = random_timetable(&mut random, 24);
        let found = differences(&timetable, allowed, MAX_TRANSFERS);
        // A slower journey can put the shown one over the 30 minutes too
        let known = |difference: &&Difference| matches!(difference.fault, Fault::Slower | Fault::NotShown);
        slower += usize::from(found.iter().any(|difference| known(&difference)));
        if let Some(wrong) = found.iter().find(|difference| !known(difference)) {
            let same = |timetable: &Timetable| {
                differences(timetable, allowed, MAX_TRANSFERS).iter().any(|other| other.fault == wrong.fault)
            };
            panic!("{wrong:?}, smallest timetable:\n{}", print(&smallest(&timetable, &same)));
        }
    }
    assert!(slower <= MAX_SLOWER_TIMETABLES, "{slower} timetables with a journey slower than the fastest");
}

/// A train that left the evening before and calls at 25:10, reached at 01:00 of the next service day.
#[test]
#[ignore = "known fault: a change onto a train of the previous service day is not found"]
fn a_night_train_that_left_the_evening_before_is_caught_after_midnight() {
    let call = |station, arrival, departure| {
        Stop { station, arrival, departure, regular: true, may_board: true, may_alight: true }
    };
    let train = |stops| Train { stops, days: Some((TODAY..TODAY + HORIZON_DAYS).collect()), live: true };
    let timetable = Timetable {
        stations: 4,
        trains: vec![
            train(vec![call(0, NO_LEG, 1_800), call(1, 3_600, NO_LEG)]),
            train(vec![call(2, NO_LEG, 79_200), call(1, 90_000, 90_600), call(3, 97_200, NO_LEG)]),
        ],
        start: 0,
        min_wait_minutes: 5,
        max_wait_minutes: 180,
    };
    let found = differences(&timetable, Changes { any_day: true, onto_itself: false }, 1);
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
                let still_wrong = |timetable: &Timetable| {
                    self::differences(timetable, allowed, MAX_TRANSFERS).iter().any(|found| found.fault == fault)
                };
                let small = smallest(&timetable, &still_wrong);
                let found = self::differences(&small, allowed, MAX_TRANSFERS);
                println!("{:?}\n{}", found.iter().find(|found| found.fault == fault).unwrap(), print(&small));
            }
        }
    }
    println!("{count} timetables, {checked} station results; per fault: timetables, results, most minutes: {seen:?}");
}

/// The timetable of a region's browser file, unzipped, with its stations' names.
fn region(path: &str) -> (Timetable, Vec<String>) {
    let data = crate::data_file::read(&std::fs::read(path).unwrap()).unwrap();
    let store = &data.store;
    let horizon = TODAY..TODAY + HORIZON_DAYS;
    let today = crate::time::parse_date(&std::env::var("ORACLE_TODAY").unwrap()).unwrap();
    let trains = (0..store.trip_count()).map(|trip| {
        let days = store.day_patterns.days(store.day_pattern(trip));
        let shifted = days.epoch_days().map(|day| day - today + TODAY).filter(|&day| day >= TODAY);
        Train {
            stops: (store.first_event(trip)..store.end_event(trip)).map(|event| Stop {
                station: store.station(event),
                arrival: store.arrival_seconds(event),
                departure: store.departure_seconds(event),
                regular: store.through_minutes(event) != crate::store::RIDE_ENDS,
                may_board: store.may_board(event),
                may_alight: store.may_alight(event),
            }).collect(),
            days: (!days.is_every_day()).then(|| shifted.collect()),
            live: store.rides_in(Mode::Live, trip),
        }
    });
    let trains: Vec<Train> = trains
        .filter(|train| train.live && horizon.clone().any(|day| train.runs_on(day)))
        .collect();
    let names = data.stations.iter()
        .map(|station| format!("{} ({})", station.name.clone().unwrap_or_default(), station.id)).collect();
    (Timetable { stations: store.station_count(), trains, start: 0, min_wait_minutes: 5, max_wait_minutes: 180 }, names)
}

#[test]
#[ignore = "exploration on a region's browser file: ORACLE_FILE, ORACLE_TODAY"]
fn real_region() {
    let number = |name: &str, default: u64| std::env::var(name).map_or(default, |value| value.parse().unwrap());
    let (mut timetable, names) = region(&std::env::var("ORACLE_FILE").unwrap());
    let calls = || timetable.trains.iter().flat_map(|train| &train.stops);
    let times = || calls().flat_map(|stop| [stop.arrival, stop.departure]).filter(|&seconds| seconds != NO_LEG);
    println!("{} stations, {} live trains in the horizon, {} without calendar, {} times: {} not on the minute, {} from \
              24:00, {} from 48:00, {} rare departures",
             timetable.stations, timetable.trains.len(),
             timetable.trains.iter().filter(|train| train.days.is_none()).count(), times().count(),
             times().filter(|seconds| seconds % 60 != 0).count(), times().filter(|&seconds| seconds >= 86_400).count(),
             times().filter(|&seconds| seconds >= 172_800).count(),
             calls().filter(|stop| stop.departure != NO_LEG && !stop.regular).count());
    let mut starts: Vec<usize> = timetable.trains.iter().flat_map(|train| &train.stops)
        .filter(|stop| stop.departure != NO_LEG && stop.regular && stop.may_board).map(|stop| stop.station).collect();
    starts.sort_unstable();
    starts.dedup();
    let mut random = Random(number("ORACLE_SEED", 1) * 7_919);
    let max_changes = number("ORACLE_CHANGES", 2) as usize;
    // Per rule and changes: compared, lost, phantom, slower, slower by over 5, over 30, most, faster
    let mut sums = vec![vec![[0i64; 8]; max_changes + 1]; 2];
    let mut faults: std::collections::BTreeMap<Fault, u64> = Default::default();
    for _ in 0..number("ORACLE_COUNT", 10) {
        timetable.start = starts[random.below(starts.len() as u64) as usize];
        for any_day in [false, true] {
            let allowed = Changes { any_day, onto_itself: true };
            let shown = &mut sums[usize::from(any_day)];
            let oracle = fastest(&timetable, allowed, max_changes);
            for (changes, minutes) in oracle.iter().enumerate() {
                shown[changes][0] += minutes.iter().flatten().count() as i64;
            }
            let mut examples = 0;
            for found in differences_from(&timetable, &oracle, max_changes) {
                let sum = &mut shown[found.changes];
                match found.fault {
                    Fault::Lost => sum[1] += 1,
                    Fault::Phantom => sum[2] += 1,
                    Fault::Slower => {
                        let by = found.engine - found.oracle;
                        sum[3] += 1;
                        sum[4] += i64::from(by > 5);
                        sum[5] += i64::from(by > 30);
                        sum[6] = sum[6].max(by);
                    }
                    Fault::TooFast => sum[7] += 1,
                    _ if any_day => *faults.entry(found.fault).or_default() += 1,
                    _ => {}
                }
                let telling = match found.fault {
                    Fault::Slower => found.engine - found.oracle > 30,
                    Fault::TooFast | Fault::NotShown => false,
                    _ => true,
                };
                if telling && examples < number("ORACLE_SHOW", 2) {
                    examples += 1;
                    println!("any day {any_day}: {} -> {}: {found:?}", names[timetable.start], names[found.station]);
                }
            }
        }
    }
    for (rule, sums) in ["contract", "any day"].iter().zip(&sums) {
        for (changes, sum) in sums.iter().enumerate() {
            println!("{rule}, {changes} changes: compared {}, lost {}, phantom {}, slower {}, over 5 min {}, over 30 {}, \
                      most {}, faster (rounding) {}", sum[0], sum[1], sum[2], sum[3], sum[4], sum[5], sum[6], sum[7]);
        }
    }
    println!("shown paths: {faults:?}");
}
