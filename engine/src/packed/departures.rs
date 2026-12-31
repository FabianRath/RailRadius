//! Which trips leave, begin and end where and when, each as one number: seconds, trip, next station and stop.
use super::timetable::{NO_TIME, Timetable};
use super::table::ByStation;

const TURNS: usize = 4;
const TURN_STEPS: usize = 24;
const STOP_BITS: u32 = 8;
const STATION_BITS: u32 = 16;
const TRIP_BITS: u32 = 20;
const TRIP_AT: u32 = STOP_BITS + STATION_BITS;
const SECONDS_AT: u32 = TRIP_AT + TRIP_BITS;
// So that times below 0 sort as well
const EARLIEST: i32 = -100_000;

/// Whether the numbers have room for the timetable: over a million trips or 65,536 stations they do not.
pub fn fits(c: &Timetable) -> bool {
    c.trip_sequence.len() < 1 << TRIP_BITS && c.latitudes.len() < 1 << STATION_BITS && c.sequences.iter().all(|stops| stops.len() <= 1 << STOP_BITS)
}

pub fn seconds_of(departure: u64) -> i32 {
    (departure >> SECONDS_AT) as i32 + EARLIEST
}

pub fn trip_of(departure: u64) -> usize {
    (departure >> TRIP_AT) as usize & ((1 << TRIP_BITS) - 1)
}

pub fn stop_of(departure: u64) -> usize {
    departure as usize & ((1 << STOP_BITS) - 1)
}

fn number(seconds: i32, trip: usize) -> u64 {
    ((seconds - EARLIEST) as u64) << SECONDS_AT | (trip as u64) << TRIP_AT
}

/// Calls with each stop the trip leaves and when, and answers when it ends.
pub fn times(c: &Timetable, trip: usize, found: &mut dyn FnMut(usize, i32)) -> i32 {
    let mut time = c.trip_base[trip];
    for (stop, times) in c.profiles[c.trip_profile[trip] as usize].chunks_exact(2).enumerate() {
        if times[0] != NO_TIME { time += times[0]; }
        if times[1] != NO_TIME {
            time += times[1];
            found(stop, time);
        }
    }
    time
}

pub fn departures(c: &Timetable) -> ByStation {
    ByStation::new(c.latitudes.len(), &|add| for trip in 0..c.trip_sequence.len() {
        let stops = &c.sequences[c.trip_sequence[trip] as usize];
        times(c, trip, &mut |stop, seconds| {
            add(stops[stop], number(seconds, trip) | u64::from(stops.get(stop + 1).copied().unwrap_or(0)) << STOP_BITS | stop as u64);
        });
    })
}

/// The trips by the station where they begin, or end.
pub fn turns(c: &Timetable, ends: bool) -> ByStation {
    ByStation::new(c.latitudes.len(), &|add| for trip in 0..c.trip_sequence.len() {
        let stops = &c.sequences[c.trip_sequence[trip] as usize];
        if ends { add(stops[stops.len() - 1], number(times(c, trip, &mut |_, _| ()), trip)); } else { add(stops[0], number(c.trip_base[trip], trip)); }
    })
}

/// Calls with each other trip that goes from the one station to the other within so many seconds of the time, and the
/// difference.
#[inline(never)]
pub fn near(departures: &ByStation, trip: usize, station: u32, to: u32, time: i32, within: i32, found: &mut dyn FnMut(usize, i32)) {
    let (all, first) = departures.from(station as usize, number(time - within, 0));
    let end = number(time + within + 1, 0);
    for &departure in all[first..].iter().take_while(|&&departure| departure < end) {
        if (departure >> STOP_BITS) as u32 & ((1 << STATION_BITS) - 1) == to && trip_of(departure) != trip { found(trip_of(departure), seconds_of(departure) - time); }
    }
}

/// The nearest trips told already that begin or end at the station after the second, or before.
#[inline(never)]
pub fn near_turns(turns: &ByStation, station: usize, second: i32, after: bool, told: &[bool], found: &mut dyn FnMut(usize, i32)) {
    let (all, place) = turns.from(station, number(second + i32::from(!after), 0));
    let mut count = 0;
    for step in 0..TURN_STEPS {
        let Some(&turn) = (if after { all.get(place + step) } else { place.checked_sub(step + 1).map(|place| &all[place]) }) else { return; };
        if told[trip_of(turn)] {
            found(trip_of(turn), (seconds_of(turn) - second).abs());
            count += 1;
            if count == TURNS { return; }
        }
    }
}
