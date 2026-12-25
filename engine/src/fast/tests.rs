use std::ops::Range;
use std::sync::Arc;

use super::build::{Source, SourceTrip, StopBits, Times, build, window};
use super::search::{Path, Query, Scratch, Search};
use super::timetable::Timetable;
use crate::days::{DayPatterns, Horizon, Mode, ServiceDays};
use crate::search::random::Random;
use crate::search::tests::{STATIONS, TODAY, random_parts};
use crate::search::{self, MAX_TRANSFERS, PathSummary, RoundSearch, SearchResult};
use crate::store::{Parts, Store};
use crate::time::NO_LEG;

const STARTS: usize = 40;
const SEEDS: u64 = 12;

/// The parts of a store as a source.
pub struct PartsSource(pub Parts);

impl Source for PartsSource {
    fn station_count(&self) -> usize {
        self.0.station_count
    }

    fn trips(&self) -> impl Iterator<Item = SourceTrip> {
        (0..self.sequence_count()).map(|trip| {
            let events = self.sequence(trip);
            SourceTrip {
                index: trip,
                first_event: events.start,
                stop_count: events.len(),
                sequence: trip,
                first_sequence_stop: events.start,
                day_pattern: self.0.trip_day_pattern[trip] as usize,
                quality: self.0.trip_quality[trip],
                profile: 0,
                base: 0,
                whole: false,
            }
        })
    }

    fn sequence_count(&self) -> usize {
        self.0.trip_first_event.len() - 1
    }

    fn sequence(&self, sequence: usize) -> Range<usize> {
        self.0.trip_first_event[sequence] as usize..self.0.trip_first_event[sequence + 1] as usize
    }

    fn station_at(&self, sequence_stop: usize) -> u32 {
        self.0.ev_station[sequence_stop] as u32
    }

    fn times(&self, trip: &SourceTrip, times: &mut Times) {
        let events = self.sequence(trip.index);
        times.set(&self.0.ev_arr_sec[events.clone()], &self.0.ev_dep_sec[events]);
    }

    fn stops(&self, trip: &SourceTrip) -> StopBits {
        let bits = |words: &[u64]| window(trip.first_event, |index| words.get(index).copied().unwrap_or(0));
        StopBits {
            no_boarding: bits(&self.0.no_boarding),
            no_alighting: bits(&self.0.no_alighting),
            regular: bits(&self.0.regular_departure),
        }
    }

    fn day_patterns(&self) -> impl Iterator<Item = ServiceDays> {
        let count = self.0.trip_day_pattern.iter().max().map_or(0, |&last| last as usize + 1);
        (0..count).map(|pattern| self.0.day_patterns.days(pattern).clone())
    }
}

/// Runs the search to its end.
pub fn run(table: &Timetable, scratch: &mut Scratch, query: Query) {
    let mut search = Search::start(table, scratch, query);
    while search.has_next_round() {
        search.next_round();
    }
    search.finish();
}

fn query(start: usize, max_transfers: usize, max_journey_minutes: Option<i32>) -> Query {
    Query { start, min_wait_minutes: 0, max_wait_minutes: 180, max_transfers, max_journey_minutes }
}

fn changes_and_minutes(path: Option<Path>) -> Option<(i32, i32)> {
    path.map(|path| (i32::from(path.transfers), i32::from(path.minutes)))
}

/// Every path of the search ported from Java.
fn ported(store: &Arc<Store>, start: usize, max_transfers: usize, horizon: Horizon) -> SearchResult {
    let masks = store.day_patterns.horizon_masks(horizon, TODAY).into();
    let mut search = RoundSearch::start(Arc::clone(store), masks, search::Scratch::new(store), Some(start),
                                        max_transfers, 0, 180, Mode::Live, horizon, TODAY).unwrap();
    while search.next_round(|_| {}) {}
    search.result()
}

/// Random trips, some of whose departures run rarely and some of whose times have seconds.
fn parts(seed: u64) -> Parts {
    let mut parts = random_parts(seed);
    let mut random = Random(seed + 1_000);
    for word in &mut parts.regular_departure {
        *word = (0..5).fold(0, |word, _| word | random.below(u64::MAX));
    }
    for event in 0..parts.ev_station.len() {
        if random.below(8) == 0 && parts.ev_arr_sec[event] >= 0 {
            parts.ev_arr_sec[event] += random.below(60) as i32;
        }
    }
    parts
}

fn table(parts: Parts, horizon: Horizon) -> Timetable {
    build(&PartsSource(parts), TODAY, Mode::Live, horizon).unwrap()
}

/// Checks each station's path from some starts of random timetables against those of the ported search.
fn compare(horizon: Horizon, max_transfers: usize, limit: Option<i32>,
           check: impl Fn(Option<(i32, i32)>, &[PathSummary], &str)) {
    for seed in 0..SEEDS {
        let store = Arc::new(Store::new(parts(seed)).unwrap());
        let table = table(parts(seed), horizon);
        let mut scratch = Scratch::new(&table, 1 + seed as usize % 4);
        for start in (0..STARTS).step_by(3) {
            let ported = ported(&store, start, max_transfers, horizon);
            run(&table, &mut scratch, query(start, max_transfers, limit));
            for station in (0..STATIONS).filter(|&station| station != start) {
                let found = changes_and_minutes(scratch.path(station, max_transfers));
                check(found, &ported.paths_of(station), &format!("seed {seed}, {start} to {station}, limit {limit:?}"));
            }
        }
    }
}

#[test]
fn it_finds_the_first_path_of_the_ported_search_to_every_station() {
    use std::cell::Cell;
    let (paths, differ) = (Cell::new(0), Cell::new(0));
    for max_transfers in [1, 2, MAX_TRANSFERS] {
        compare(Horizon::FourWeeks, max_transfers, None, |found, ported, search| {
            let first = ported.first().map(|path| (path.transfers, path.duration_minutes));
            assert_eq!(found.map(|(changes, _)| changes), first.map(|(changes, _)| changes), "{search}");
            paths.set(paths.get() + 1);
            // The two drop other rides that are no use on most days
            differ.set(differ.get() + usize::from(found != first));
        });
    }
    assert!(differ.get() * 200 < paths.get(), "{} of {} differ", differ.get(), paths.get());
}

#[test]
fn over_the_whole_timetable_it_finds_the_first_path_of_the_ported_search() {
    compare(Horizon::WholeTimetable, MAX_TRANSFERS, None, |found, ported, search| {
        assert_eq!(found, ported.first().map(|path| (path.transfers, path.duration_minutes)), "{search}");
    });
}

#[test]
fn within_a_journey_limit_no_station_the_ported_search_shows_is_lost_or_takes_more_changes() {
    for limit in [90, 200, 400] {
        for horizon in [Horizon::FourWeeks, Horizon::WholeTimetable] {
            compare(horizon, MAX_TRANSFERS, Some(limit), |found, ported, search| {
                assert!(found.is_none_or(|(_, minutes)| minutes <= limit), "{search}: too long");
                if let Some(shown) = ported.iter().find(|path| path.duration_minutes <= limit) {
                    let (changes, _) = found.unwrap_or_else(|| panic!("{search}: lost, {shown:?}"));
                    assert!(changes <= shown.transfers, "{search}: {changes} changes, not {shown:?}");
                }
            });
        }
    }
}

#[test]
fn a_timetable_without_a_trip_that_runs_finds_nothing() {
    let mut none = parts(0);
    none.trip_first_event.truncate(1);
    (none.trip_day_pattern, none.trip_quality) = (Vec::new(), Vec::new());
    // The random days lie around TODAY: long after them no trip runs
    for (parts, today) in [(parts(0), 2 * TODAY), (none, TODAY)] {
        let table = build(&PartsSource(parts), today, Mode::Live, Horizon::FourWeeks).unwrap();
        let mut scratch = Scratch::new(&table, 1);
        for limit in [None, Some(300)] {
            run(&table, &mut scratch, query(0, MAX_TRANSFERS, limit));
            assert!((0..STATIONS).all(|station| scratch.path(station, MAX_TRANSFERS).is_none()));
        }
    }
}

/// A train that calls at station 1 twice, with a departure in between that runs too rarely to be ridden: the ride to
/// station 1 can't go on with it, and changing onto it there is no change.
#[test]
fn a_train_met_again_on_the_same_day_hides_no_later_way() {
    let clock = |hours: i32, minutes: i32| (hours * 60 + minutes) * 60;
    let trips: [&[(i32, i32)]; 3] = [
        &[(0, clock(10, 0)), (1, clock(10, 10)), (2, clock(10, 20)), (1, clock(10, 31)), (3, clock(10, 50))],
        &[(1, clock(11, 0)), (4, clock(11, 10))],
        &[(4, clock(11, 30)), (3, clock(11, 50))],
    ];
    const RARE_DEPARTURE: usize = 2;
    let mut trip_first_event = vec![0];
    let (mut ev_station, mut ev_arr_sec, mut ev_dep_sec) = (Vec::new(), Vec::new(), Vec::new());
    for trip in trips {
        for (stop, &(station, seconds)) in trip.iter().enumerate() {
            ev_station.push(station);
            ev_arr_sec.push(if stop == 0 { NO_LEG } else { seconds });
            ev_dep_sec.push(if stop + 1 == trip.len() { NO_LEG } else { seconds });
        }
        trip_first_event.push(ev_station.len() as i32);
    }
    let every_day = ServiceDays::new(TODAY / 64, vec![u64::MAX; 2]);
    let table = table(Parts {
        station_count: 5,
        trip_first_event,
        ev_station,
        ev_dep_sec,
        ev_arr_sec,
        no_boarding: vec![0],
        no_alighting: vec![0],
        day_patterns: DayPatterns::new(vec![every_day; trips.len()]),
        trip_day_pattern: vec![0, 1, 2],
        trip_quality: vec![0; trips.len()],
        regular_departure: vec![!(1 << RARE_DEPARTURE)],
    }, Horizon::FourWeeks);
    let mut scratch = Scratch::new(&table, 1);
    for limit in [None, Some(300)] {
        run(&table, &mut scratch, query(0, 2, limit));
        assert_eq!(changes_and_minutes(scratch.path(3, 2)), Some((2, 110)));
    }
}

/// Two direct trains, the slower one on more days, but only if those long after the horizon's masks count too.
#[test]
fn over_the_whole_timetable_every_day_of_a_long_calendar_counts() {
    const FIRST_WORD: i32 = TODAY / 64 + 1;
    let dates = |words: &[usize]| {
        let mut calendar = vec![0; 20];
        words.iter().for_each(|&word| calendar[word] = u64::MAX);
        ServiceDays::new(FIRST_WORD, calendar)
    };
    let table = table(Parts {
        station_count: 2,
        trip_first_event: vec![0, 2, 4],
        ev_station: vec![0, 1, 0, 1],
        ev_dep_sec: vec![36_000, NO_LEG, 36_000, NO_LEG],
        ev_arr_sec: vec![NO_LEG, 39_600, NO_LEG, 40_200],
        no_boarding: vec![0],
        no_alighting: vec![0],
        day_patterns: DayPatterns::new(vec![dates(&[0]), dates(&[1, 12, 19])]),
        trip_day_pattern: vec![0, 1],
        trip_quality: vec![0; 2],
        regular_departure: vec![u64::MAX],
    }, Horizon::WholeTimetable);
    let mut scratch = Scratch::new(&table, 1);
    run(&table, &mut scratch, query(0, 0, None));
    assert_eq!(changes_and_minutes(scratch.path(1, 0)), Some((0, 70)));
}
