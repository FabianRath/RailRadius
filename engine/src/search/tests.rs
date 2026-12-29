use super::build::{build, window};
use super::columns::{Columns, ColumnsSource};
use super::random::Random;
use super::search::{Path, Query, Scratch, Search};
use super::timetable::Timetable;
use crate::days::{Horizon, Mode, ServiceDays};
use crate::time::NO_LEG;

const STATIONS: usize = 300;
const TRIPS: usize = 3_000;
pub const STOPS_PER_TRIP: usize = 6;
const LONGEST_HOP: u64 = 4;
pub const TODAY: i32 = 20_000;
const MAX_TRANSFERS: usize = 10;
// Beyond every journey of the random timetables
const LONGEST_JOURNEY: i32 = 30_000;
const STARTS: usize = 40;
const SEEDS: u64 = 12;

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

/// Trips that hop along a line of stations, either way, at random times and on random days: far stations take several
/// changes, and rides overtake each other, tie and leave days that only slower ones run on.
fn random_columns(seed: u64, trips: usize, stops_per_trip: usize) -> Columns {
    // From 0 only zeros would follow
    let mut random = Random(seed + 1);
    let patterns: Vec<ServiceDays> =
        (0..12).map(|_| ServiceDays::new(TODAY / 64, vec![random.below(u64::MAX); 2])).collect();
    let (mut ev_station, mut ev_dep_sec, mut ev_arr_sec) = (Vec::new(), Vec::new(), Vec::new());
    let mut trip_day_pattern = Vec::new();
    for _ in 0..trips {
        let mut seconds = random.below(1_440) as i32 * 60;
        let mut station = random.below(STATIONS as u64) as usize;
        let backwards = random.below(2) == 1;
        for stop in 0..stops_per_trip {
            ev_station.push(station as i32);
            ev_arr_sec.push(if stop == 0 { NO_LEG } else { seconds });
            seconds += 60;
            ev_dep_sec.push(if stop == stops_per_trip - 1 { NO_LEG } else { seconds });
            seconds += 60 * (5 + random.below(40) as i32);
            let hop = 1 + random.below(LONGEST_HOP) as usize;
            station = (station + if backwards { STATIONS - hop } else { hop }) % STATIONS;
        }
        trip_day_pattern.push(random.below(patterns.len() as u64) as i32);
    }
    let event_count = ev_station.len();
    Columns {
        station_count: STATIONS,
        trip_first_event: (0..=trips).map(|trip| (trip * stops_per_trip) as i32).collect(),
        ev_station,
        ev_dep_sec,
        ev_arr_sec,
        // About one stop in 16 each
        no_boarding: random_words(&mut random, event_count),
        no_alighting: random_words(&mut random, event_count),
        day_patterns: patterns,
        trip_day_pattern,
        trip_quality: vec![0; trips],
        regular_departure: vec![u64::MAX; event_count.div_ceil(64)],
    }
}

/// A bit per event, set for about one in 16.
fn random_words(random: &mut Random, event_count: usize) -> Vec<u64> {
    (0..event_count.div_ceil(64)).map(|_| (0..4).fold(u64::MAX, |word, _| word & random.below(u64::MAX))).collect()
}

/// Random trips, some of whose departures run rarely and some of whose times have seconds.
pub fn parts(seed: u64) -> Columns {
    rarely_and_to_the_second(random_columns(seed, TRIPS, STOPS_PER_TRIP), seed)
}

pub fn long_parts(seed: u64, trips: usize, stops_per_trip: usize) -> Columns {
    rarely_and_to_the_second(random_columns(seed, trips, stops_per_trip), seed)
}

fn rarely_and_to_the_second(mut parts: Columns, seed: u64) -> Columns {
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

fn table(parts: Columns, horizon: Horizon) -> Timetable {
    build(&ColumnsSource::new(&parts), TODAY, Mode::Live, horizon).unwrap()
}

#[test]
fn the_first_pass_leaves_out_nothing_a_search_without_it_finds() {
    let (mut paths, mut differ) = (0, 0);
    for seed in 0..SEEDS {
        let horizon = if seed % 2 == 0 { Horizon::FourWeeks } else { Horizon::WholeTimetable };
        let table = table(parts(seed), horizon);
        let (mut scratch, mut other) = (Scratch::new(&table, 1 + seed as usize % 4), Scratch::new(&table, 1));
        for start in (0..STARTS).step_by(3) {
            for max_transfers in [1, 2, 5, MAX_TRANSFERS] {
                run(&table, &mut scratch, query(start, max_transfers, None));
                run(&table, &mut other, query(start, max_transfers, Some(LONGEST_JOURNEY)));
                for station in 0..STATIONS {
                    let [found, expected] = [&scratch, &other]
                        .map(|scratch| changes_and_minutes(scratch.path(station, max_transfers)));
                    assert_eq!(found.map(|(changes, _)| changes), expected.map(|(changes, _)| changes),
                               "seed {seed}, {start} to {station} with {max_transfers} changes");
                    paths += 1;
                    // The search without it also sees rides on days settled before, and may find another one regular
                    differ += usize::from(found != expected);
                }
            }
        }
    }
    assert!(differ * 20_000 < paths, "{differ} of {paths} differ");
}

#[test]
fn a_stations_events_are_in_the_order_of_their_seconds() {
    let table = table(parts(0), Horizon::FourWeeks);
    for station in 0..STATIONS {
        for list in [&table.departures, &table.arrivals] {
            let events = list.range(station).map(|position| (list.seconds(position), list.place(position)));
            assert!(events.is_sorted(), "at station {station}");
        }
    }
}

#[test]
fn results_do_not_depend_on_the_number_of_threads() {
    use Horizon::{FourWeeks, WholeTimetable};
    for (horizon, limit) in [(FourWeeks, None), (FourWeeks, Some(300)), (WholeTimetable, None)] {
        let table = table(parts(SEEDS), horizon);
        let mut one = Scratch::new(&table, 1);
        for threads in [2, 4] {
            let mut several = Scratch::new(&table, threads);
            for start in (0..STARTS).step_by(5) {
                let query = query(start, MAX_TRANSFERS, limit);
                let rides = |scratch: &Scratch| -> Vec<Vec<(u32, u32)>> {
                    let path = |station| scratch.path(station, MAX_TRANSFERS);
                    let rides =
                        |path| scratch.rides_back(path).map(|(ride, left_at)| (ride.departure, left_at)).collect();
                    (0..STATIONS).map(|station| path(station).map(rides).unwrap_or_default()).collect()
                };
                run(&table, &mut one, query);
                run(&table, &mut several, query);
                assert_eq!(rides(&one), rides(&several), "{threads} threads from {start}, {horizon:?}, {limit:?}");
            }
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
        let table = build(&ColumnsSource::new(&parts), today, Mode::Live, Horizon::FourWeeks).unwrap();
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
    let table = table(Columns {
        station_count: 5,
        trip_first_event,
        ev_station,
        ev_dep_sec,
        ev_arr_sec,
        no_boarding: vec![0],
        no_alighting: vec![0],
        day_patterns: vec![every_day; trips.len()],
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

/// A trip's bits start anywhere in a word: from most places its 128 bits lie in three of them.
#[test]
fn a_window_holds_the_bits_from_its_index_on() {
    let mut random = Random(3);
    let words: [u64; 4] = std::array::from_fn(|_| random.below(u64::MAX));
    let bit = |index: usize| u128::from(words[index / 64] >> (index % 64) & 1);
    for from in [0, 1, 63, 64, 100] {
        let want = (0..128).fold(0, |bits, at| bits | bit(from + at) << at);
        assert_eq!(window(from, |word| words[word]), want, "from {from}");
    }
}

/// Two direct trains, the slower one on more days, but only if those count on which no journey can begin any more. A
/// calendar of ten years would else make every other train a rare one.
#[test]
fn over_the_whole_timetable_the_days_it_looks_ahead_count() {
    const FIRST_WORD: i32 = TODAY / 64 + 1;
    let dates = |words: &[usize]| {
        let mut calendar = vec![0; 20];
        words.iter().for_each(|&word| calendar[word] = u64::MAX);
        ServiceDays::new(FIRST_WORD, calendar)
    };
    let table = table(Columns {
        station_count: 2,
        trip_first_event: vec![0, 2, 4],
        ev_station: vec![0, 1, 0, 1],
        ev_dep_sec: vec![36_000, NO_LEG, 36_000, NO_LEG],
        ev_arr_sec: vec![NO_LEG, 39_600, NO_LEG, 40_200],
        no_boarding: vec![0],
        no_alighting: vec![0],
        day_patterns: vec![dates(&[0]), dates(&[1, 12, 19])],
        trip_day_pattern: vec![0, 1],
        trip_quality: vec![0; 2],
        regular_departure: vec![u64::MAX],
    }, Horizon::WholeTimetable);
    let mut scratch = Scratch::new(&table, 1);
    run(&table, &mut scratch, query(0, 0, None));
    assert_eq!(changes_and_minutes(scratch.path(1, 0)), Some((0, 60)));
}
