//! The search checked against one too simple to be wrong ([`fastest`]), on random small timetables: each station it can
//! reach is found with the fewest changes there are, within a journey limit and without, and each path is a journey
//! that runs. Where they differ, the timetable is cut down to the smallest that still differs and printed.
//!
//! Which of a station's journeys is shown (B26) it doesn't check, only that it is at most half an hour slower than the
//! fastest.

use super::choice::MAX_SLOWER_MINUTES;
use super::build::build;
use super::lists::{stop_of, trip_of};
use super::search::{Query, Scratch};
use super::tests::{PartsSource, run};
use crate::days::{Horizon, Mode};
use crate::search::MAX_TRANSFERS;
use crate::search::oracle::{Changes, TODAY, Taken, Timetable, fastest, journey, print, random_timetable, smallest};
use crate::search::random::Random;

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
}

struct Difference {
    fault: Fault,
    station: usize,
    limit: Option<i32>,
    detail: String,
}

/// Changes only between trains of the same or the next service day, and never from a train onto itself.
const ALLOWED: Changes = Changes { any_day: false, onto_itself: false };
const LIMITS: [Option<i32>; 4] = [None, Some(60), Some(180), Some(600)];

fn differences(timetable: &Timetable, threads: usize) -> Vec<Difference> {
    let fastest = fastest(timetable, ALLOWED, MAX_TRANSFERS);
    let table = build(&PartsSource(timetable.parts()), TODAY, Mode::Live, Horizon::FourWeeks).unwrap();
    let mut scratch = Scratch::new(&table, threads);
    let mut differences = Vec::new();
    for limit in LIMITS {
        run(&table, &mut scratch, Query {
            start: timetable.start,
            min_wait_minutes: timetable.min_wait_minutes,
            max_wait_minutes: timetable.max_wait_minutes,
            max_transfers: MAX_TRANSFERS,
            max_journey_minutes: limit,
        });
        for station in (0..timetable.stations).filter(|&station| station != timetable.start) {
            let within = |minutes: i64| limit.is_none_or(|limit| minutes <= i64::from(limit));
            let expected = (0..=MAX_TRANSFERS)
                .find_map(|changes| fastest[changes][station].filter(|&minutes| within(minutes)).map(|m| (changes, m)));
            let mut add = |fault, detail| differences.push(Difference { fault, station, limit, detail });
            let path = scratch.path(station, MAX_TRANSFERS);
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
                // A part of a train starts at a later stop of it
                let first = |place: u32| table.event(place) - stop_of(place) - first_event(timetable, train);
                Taken { train, board: first(board) + stop_of(board), alight: first(alight) + stop_of(alight) }
            }).collect();
            rides.reverse();
            match journey(timetable, &rides, station) {
                Ok((length, _)) if length != minutes => add(Fault::BrokenPath, format!("{minutes} min, not {length}")),
                Ok((_, days)) if days.is_empty() => add(Fault::NoDay, format!("{rides:?}")),
                Ok(_) => {}
                Err(error) => add(Fault::BrokenPath, error),
            }
        }
    }
    differences
}

fn first_event(timetable: &Timetable, train: usize) -> usize {
    timetable.trains[..train].iter().map(|train| train.stops.len()).sum()
}

/// Some trains have no calendar: they run every day.
fn random(random: &mut Random) -> Timetable {
    let mut timetable = random_timetable(random, 24);
    for train in &mut timetable.trains {
        if random.below(16) == 0 {
            train.days = None;
        }
    }
    timetable
}

/// The smallest timetable that still has the fault, with one of its differences.
fn example(timetable: &Timetable, threads: usize, fault: Fault) -> String {
    let faulty = |timetable: &Timetable| {
        differences(timetable, threads).into_iter().find(|difference| difference.fault == fault)
    };
    let smallest = smallest(timetable, &|timetable| faulty(timetable).is_some());
    let Difference { station, limit, detail, .. } = faulty(&smallest).unwrap();
    format!("{fault:?}: station {station}, limit {limit:?}: {detail}\n{}", print(&smallest))
}

const TIMETABLES: usize = 1_000;
const SEED: u64 = 11;
/// Allowed where a ride is dropped as others together cover its days, one of them slower (search.md): then a faster
/// journey can be missed, and within a limit one that keeps to it. Raise it only if every example shows that case
const MAX_SLOWER_TIMETABLES: usize = 4;

#[test]
fn random_timetables_give_what_a_search_without_shortcuts_finds() {
    let mut numbers = Random(SEED);
    let mut slower = Vec::new();
    for index in 0..TIMETABLES {
        let (timetable, threads) = (random(&mut numbers), 1 + index % 4);
        let found = differences(&timetable, threads);
        let known = |difference: &Difference| {
            difference.fault == Fault::TooSlow
                || difference.limit.is_some() && matches!(difference.fault, Fault::Lost | Fault::MoreChanges)
        };
        if let Some(wrong) = found.iter().find(|difference| !known(difference)) {
            panic!("{}", example(&timetable, threads, wrong.fault));
        }
        if let Some(difference) = found.first() {
            slower.push(example(&timetable, threads, difference.fault));
        }
    }
    assert!(slower.len() <= MAX_SLOWER_TIMETABLES, "{} timetables with a journey missed, such as:\n{}", slower.len(),
            slower.join("\n"));
}

/// Explores rather than checks: how often each fault turns up, with the smallest timetable of the first ones.
#[test]
#[ignore = "exploration: ORACLE_COUNT=100000 cargo test --release -- --ignored --nocapture fast::oracle::survey"]
fn survey() {
    let number = |name: &str, default: u64| std::env::var(name).map_or(default, |value| value.parse().unwrap());
    let mut numbers = Random(number("ORACLE_SEED", 1) * 7_919);
    let mut seen: std::collections::BTreeMap<(Fault, Option<i32>), u64> = Default::default();
    let count = number("ORACLE_COUNT", 20_000);
    for index in 0..count {
        let (timetable, threads) = (random(&mut numbers), 1 + index as usize % 4);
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
