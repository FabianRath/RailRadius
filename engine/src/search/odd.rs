//! A second digest, over timetables with what the first one's never have: times that run backwards inside a trip,
//! stations called at twice, also in a row, trips of one stop and of 127, missing times, trips on later days, twins,
//! hubs with many events at the same second, days before today and in every period, and sources that say a trip has
//! every time (`whole`, as browser files do).

use std::hash::{DefaultHasher, Hasher};

use super::build::{Source, SourceTrip, StopBits, Times, build};
use super::columns::{Columns, ColumnsSource};
use super::oracle::{DIGEST_SEARCHES, feed_built};
use super::random::Random;
use super::search::Query;
use crate::days::ServiceDays;
use crate::time::NO_LEG;

const TODAY: i32 = 20_000;
const PATTERNS: usize = 30;

/// A kind of timetable and how many of them one line of the digest covers.
#[derive(Clone, Copy)]
struct Shape {
    name: &'static str,
    stations: (u64, u64),
    trips: (u64, u64),
    stops: u64,
    // Departures on a grid of this many minutes over this many of them: a coarse one gives many equal seconds
    grid: (i32, u64),
    timetables: u64,
    starts: usize,
}

const SHAPES: [Shape; 4] = [
    Shape { name: "small", stations: (3, 12), trips: (4, 60), stops: 6, grid: (1, 1_440), timetables: 250, starts: 1 },
    Shape { name: "hub", stations: (8, 5), trips: (300, 300), stops: 5, grid: (15, 24), timetables: 4, starts: 2 },
    Shape { name: "long", stations: (60, 40), trips: (150, 100), stops: 127, grid: (5, 288), timetables: 2, starts: 2 },
    // Large enough for the sizes that ship (verify/digest-production.sh)
    Shape { name: "huge", stations: (1_500, 1), trips: (40_000, 1), stops: 14, grid: (1, 1_440), timetables: 1,
            starts: 2 },
];

/// The trips' columns while they are written.
#[derive(Default)]
struct Trips {
    first_event: Vec<i32>,
    station: Vec<i32>,
    departure: Vec<i32>,
    arrival: Vec<i32>,
    pattern: Vec<i32>,
    quality: Vec<u8>,
}

fn columns(numbers: &mut Random, shape: Shape) -> Columns {
    let stations = shape.stations.0 + numbers.below(shape.stations.1);
    let count = shape.trips.0 + numbers.below(shape.trips.1);
    let patterns: Vec<ServiceDays> = (0..PATTERNS).map(|_| pattern(numbers)).collect();
    let mut trips = Trips { first_event: vec![0], ..Trips::default() };
    for trip in 0..count {
        if trip > 0 && numbers.below(6) == 0 {
            twin(numbers, &mut trips);
        } else {
            add_trip(numbers, &mut trips, shape, stations);
        }
        trips.first_event.push(trips.station.len() as i32);
        trips.pattern.push(numbers.below(PATTERNS as u64) as i32);
        trips.quality.push([0, 0, 0, 0, 0, 1, 2, 0b100, 0b101][numbers.below(9) as usize]);
    }
    let events = trips.station.len();
    // About one event in this many has its bit set
    let mut bits = |one_in: u64| {
        let mut words = vec![0u64; events.div_ceil(64)];
        for event in 0..events {
            words[event / 64] |= u64::from(numbers.below(one_in) == 0) << (event % 64);
        }
        words
    };
    let (no_boarding, no_alighting) = (bits(16), bits(16));
    let regular_departure = bits(25).iter().map(|word| !word).collect();
    Columns {
        station_count: stations as usize,
        trip_first_event: trips.first_event,
        ev_station: trips.station,
        ev_dep_sec: trips.departure,
        ev_arr_sec: trips.arrival,
        no_boarding,
        no_alighting,
        day_patterns: patterns,
        trip_day_pattern: trips.pattern,
        trip_quality: trips.quality,
        regular_departure,
    }
}

/// Every day, or words that begin before or after today's and reach into any period of the whole timetable.
fn pattern(numbers: &mut Random) -> ServiceDays {
    if numbers.below(8) == 0 {
        return ServiceDays::every_day();
    }
    let first_word = TODAY / 64 - 2 + numbers.below(5) as i32;
    let length = 1 + numbers.below(7);
    let thin = numbers.below(3);
    let words = (0..length).map(|_| {
        (0..thin).fold(numbers.below(u64::MAX), |word, _| word & numbers.below(u64::MAX))
    });
    ServiceDays::new(first_word, words.collect())
}

fn seconds(numbers: &mut Random) -> i32 {
    if numbers.below(3) == 0 { numbers.below(60) as i32 } else { 0 }
}

/// The time a leg or dwell later; rarely an earlier one, within the hour before or far beyond it, as when a feed runs
/// past midnight without counting on.
fn later(numbers: &mut Random, time: i32, minutes: u64) -> i32 {
    let step = match numbers.below(120) {
        0 | 1 => -(60 * (1 + numbers.below(60) as i32)),
        2 => -(60 * (61 + numbers.below(540) as i32)),
        3..=12 => return time,
        _ => 60 * numbers.below(minutes) as i32 + seconds(numbers),
    };
    (time + step).max(0)
}

fn add_trip(numbers: &mut Random, trips: &mut Trips, shape: Shape, stations: u64) {
    let longest = shape.stops;
    let stops = match numbers.below(30) {
        0 => 1,
        1 if longest > 64 => longest,
        _ if longest > 64 => 2 + numbers.below(longest - 1),
        _ => 2 + numbers.below(longest - 1),
    };
    let days_later = [0, 0, 0, 0, 0, 1, 1, 2][numbers.below(8) as usize];
    let mut time = days_later * 86_400 + 60 * shape.grid.0 * numbers.below(shape.grid.1) as i32 + seconds(numbers);
    // Long trips hop along the stations, so that far ones take changes; a few turn back
    let mut station = numbers.below(stations);
    let mut without_leg = false;
    for stop in 0..stops {
        if stop > 0 {
            station = match numbers.below(12) {
                0 => station,
                1 => numbers.below(stations),
                _ => (station + 1 + numbers.below(3)) % stations,
            };
            time = later(numbers, time, 30);
        }
        trips.station.push(station as i32);
        trips.arrival.push(if stop == 0 || without_leg && numbers.below(2) == 0 { NO_LEG } else { time });
        time = later(numbers, time, 5);
        without_leg = stop + 1 < stops && numbers.below(50) == 0;
        trips.departure.push(if stop + 1 == stops || without_leg { NO_LEG } else { time });
    }
}

/// An earlier trip again, now and then with a later end.
fn twin(numbers: &mut Random, trips: &mut Trips) {
    let of = numbers.below(trips.first_event.len() as u64 - 1) as usize;
    let events = trips.first_event[of] as usize..trips.first_event[of + 1] as usize;
    trips.station.extend_from_within(events.clone());
    trips.departure.extend_from_within(events.clone());
    trips.arrival.extend_from_within(events);
    let last = trips.arrival.len() - 1;
    if numbers.below(3) == 0 && trips.arrival[last] != NO_LEG {
        trips.arrival[last] += 60 * (1 + numbers.below(20) as i32);
    }
}

/// The columns as a source that says which trips have every time, as browser files do.
pub(super) struct Whole<'a>(pub ColumnsSource<'a>, pub &'a Columns);

impl Source for Whole<'_> {
    fn station_count(&self) -> usize {
        self.0.station_count()
    }

    fn trips(&self) -> impl Iterator<Item = SourceTrip> {
        self.0.trips().map(|trip| {
            let (first, end) = (trip.first_event, trip.first_event + trip.stop_count);
            let whole = (first..end).all(|event| {
                (event == first || self.1.ev_arr_sec[event] != NO_LEG)
                    && (event + 1 == end || self.1.ev_dep_sec[event] != NO_LEG)
            });
            SourceTrip { whole, ..trip }
        })
    }

    fn sequence_count(&self) -> usize {
        self.0.sequence_count()
    }

    fn sequence(&self, sequence: usize) -> std::ops::Range<usize> {
        self.0.sequence(sequence)
    }

    fn station_at(&self, sequence_stop: usize) -> u32 {
        self.0.station_at(sequence_stop)
    }

    fn times(&self, trip: &SourceTrip, times: &mut Times) {
        self.0.times(trip, times)
    }

    fn stops(&self, trip: &SourceTrip) -> StopBits {
        self.0.stops(trip)
    }

    fn day_pattern_count(&self) -> usize {
        self.0.day_pattern_count()
    }

    fn day_patterns(&self) -> impl Iterator<Item = ServiceDays> {
        self.0.day_patterns()
    }
}

/// Feeds the timetables of one line, numbered for its shape, into the two hashes.
fn feed_shape(shape: Shape, number: u64, hashes: &mut [DefaultHasher; 2]) {
    let mut numbers = Random((number + 1).wrapping_mul(0xD6E8_FEB8_6659_FD93) ^ shape.stops);
    // Days vary with the date: some runs start on a Monday, others mid week
    let today = TODAY + (number % 7) as i32;
    for index in 0..shape.timetables {
        let columns = columns(&mut numbers, shape);
        let mut queries = Vec::new();
        for _ in 0..shape.starts {
            // A station that trips call at
            let start = columns.ev_station[numbers.below(columns.ev_station.len() as u64) as usize] as usize;
            let (min_wait_minutes, max_wait_minutes) =
                [(0, 180), (5, 180), (0, 0), (10, 10), (0, 360), (30, 60)][numbers.below(6) as usize];
            queries.extend(DIGEST_SEARCHES.iter().chain(&[(10, Some(3_000))]).map(|&(max_transfers, limit)| Query {
                start,
                min_wait_minutes,
                max_wait_minutes,
                max_transfers,
                max_journey_minutes: limit,
            }));
        }
        let several = shape.timetables < 100 || index % 20 == 0;
        feed_built(&columns, |mode, horizon| {
            let source = ColumnsSource::new(&columns);
            let table = if index % 2 == 0 {
                build(&source, today, mode, horizon)
            } else {
                build(&Whole(source, &columns), today, mode, horizon)
            };
            table.unwrap()
        }, &queries, several, hashes);
    }
}

/// Run like `search::oracle::digest`, and compared the same way. `DIGEST_ODD` says how many lines per shape.
#[test]
#[ignore = "comparison: cargo test --release -- --ignored --nocapture search::odd::digest_odd"]
fn digest_odd() {
    let counts = std::env::var("DIGEST_ODD").unwrap_or_else(|_| "24 12 12 3".to_string());
    let jobs: Vec<(Shape, u64)> = SHAPES.into_iter().zip(counts.split(' '))
        .flat_map(|(shape, count)| (0..count.parse().unwrap()).map(move |number| (shape, number)))
        .collect();
    let next = std::sync::atomic::AtomicUsize::new(0);
    let done = std::sync::Mutex::new(vec![String::new(); jobs.len()]);
    std::thread::scope(|scope| {
        for _ in 0..std::thread::available_parallelism().map_or(1, usize::from) {
            scope.spawn(|| loop {
                let job = next.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                let Some(&(shape, number)) = jobs.get(job) else { break };
                let mut hashes = [DefaultHasher::new(), DefaultHasher::new()];
                feed_shape(shape, number, &mut hashes);
                let [rides, calls] = hashes.map(|hash| hash.finish());
                done.lock().unwrap()[job] = format!("odd {} {number}: {rides:016x} {calls:016x}", shape.name);
            });
        }
    });
    for line in done.into_inner().unwrap() {
        println!("{line}");
    }
}
