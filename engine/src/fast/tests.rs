use std::ops::Range;
use std::sync::Arc;

use super::build::{Source, SourceTrip, StopBits, Times, build, window};
use super::search::{FastSearch, NO_RIDE, Scratch};
use crate::days::{DayPatterns, ServiceDays};
use crate::search::random::Random;
use crate::search::tests::{STATIONS, TODAY, random_parts, search};
use crate::search::{self, MAX_TRANSFERS};
use crate::store::{NO_LEG, Parts, Store};

const STARTS: usize = 40;
const SEEDS: u64 = 12;

/// The parts of a store as a source.
struct Whole {
    parts: Parts,
}

impl Source for Whole {
    fn station_count(&self) -> usize {
        self.parts.station_count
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
                day_pattern: self.parts.trip_day_pattern[trip] as usize,
                quality: self.parts.trip_quality[trip],
                profile: 0,
                base: 0,
                whole: false,
            }
        })
    }

    fn sequence_count(&self) -> usize {
        self.parts.trip_first_event.len() - 1
    }

    fn sequence(&self, sequence: usize) -> Range<usize> {
        self.parts.trip_first_event[sequence] as usize..self.parts.trip_first_event[sequence + 1] as usize
    }

    fn station_at(&self, sequence_stop: usize) -> u32 {
        self.parts.ev_station[sequence_stop] as u32
    }

    fn times(&self, trip: &SourceTrip, times: &mut Times) {
        let events = self.sequence(trip.index);
        times.set(&self.parts.ev_arr_sec[events.clone()], &self.parts.ev_dep_sec[events]);
    }

    fn stops(&self, trip: &SourceTrip) -> StopBits {
        let bits = |words: &[u64]| window(trip.first_event, |index| words.get(index).copied().unwrap_or(0));
        StopBits {
            no_boarding: bits(&self.parts.no_boarding),
            no_alighting: bits(&self.parts.no_alighting),
            regular: bits(&self.parts.regular_departure),
        }
    }

    fn dates_from(&self, today: i32) -> Option<Vec<u64>> {
        let patterns = &self.parts.day_patterns;
        (!patterns.has_every_day()).then(|| patterns.dates_from(today))
    }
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

#[test]
fn it_finds_the_first_path_of_the_whole_search_to_every_station() {
    let (mut paths, mut differ) = (0, 0);
    for seed in 0..SEEDS {
        let store = Arc::new(Store::new(parts(seed)).unwrap());
        let table = build(&Whole { parts: parts(seed) }, TODAY).unwrap();
        let mut scratch = Scratch::new(&table, 1 + seed as usize % 4);
        for start in 0..STARTS {
            for transfers in [1, 2, MAX_TRANSFERS] {
                let mut whole = search(&store, search::Scratch::new(&store), start, transfers);
                while whole.next_round(|_| {}) {}
                let whole = whole.result();
                let mut fast = FastSearch::start(&table, &mut scratch, start, 0, 180, transfers);
                fast.next_round();
                for _ in 0..transfers {
                    fast.next_round();
                }
                for station in (0..STATIONS).filter(|&station| station != start) {
                    let path = fast.path(station);
                    let expected = whole.paths_of(station).first().copied();
                    let found = (path.ride != NO_RIDE).then(|| (i32::from(path.transfers), i32::from(path.minutes)));
                    paths += 1;
                    if found != expected.map(|path| (path.transfers, path.duration_minutes)) {
                        differ += 1;
                        println!("seed {seed} start {start} x{transfers} to {station}: {found:?}, not {expected:?}");
                    }
                }
            }
        }
    }
    println!("{differ} of {paths} differ");
    assert!(differ * 200 < paths);
}

#[test]
fn a_timetable_without_a_trip_that_runs_finds_nothing() {
    let past = parts(0);
    let mut none = parts(0);
    none.trip_first_event.truncate(1);
    (none.trip_day_pattern, none.trip_quality) = (Vec::new(), Vec::new());
    // The random days lie around TODAY: long after them no trip runs
    for (parts, today) in [(past, 2 * TODAY), (none, TODAY)] {
        let table = build(&Whole { parts }, today).unwrap();
        let mut scratch = Scratch::new(&table, 1);
        let mut fast = FastSearch::start(&table, &mut scratch, 0, 0, 180, MAX_TRANSFERS);
        for _ in 0..=MAX_TRANSFERS {
            assert!(fast.next_round().is_empty());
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
    let parts = || {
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
        Parts {
            station_count: 5,
            trip_first_event,
            ev_station,
            ev_dep_sec,
            ev_arr_sec,
            no_boarding: vec![0],
            no_alighting: vec![0],
            day_patterns: DayPatterns::new(vec![ServiceDays::new(TODAY / 64, vec![u64::MAX; 2])]),
            trip_day_pattern: vec![0; trips.len()],
            trip_quality: vec![0; trips.len()],
            regular_departure: vec![!(1 << RARE_DEPARTURE)],
        }
    };
    let store = Arc::new(Store::new(parts()).unwrap());
    let mut whole = search(&store, search::Scratch::new(&store), 0, 2);
    while whole.next_round(|_| {}) {}
    let expected = whole.result().paths_of(3).first().map(|path| (path.transfers, path.duration_minutes));
    assert_eq!(expected, Some((2, 110)));
    let table = build(&Whole { parts: parts() }, TODAY).unwrap();
    let mut scratch = Scratch::new(&table, 1);
    let mut fast = FastSearch::start(&table, &mut scratch, 0, 0, 180, 2);
    for _ in 0..3 {
        fast.next_round();
    }
    let path = fast.path(3);
    assert!(path.ride != NO_RIDE, "station 3 is lost");
    assert_eq!((i32::from(path.transfers), i32::from(path.minutes)), (2, 110));
}
