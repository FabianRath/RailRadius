//! The arrivals a station's departures are boarded from: among those whose wait lies in the limits, for each day the
//! one with the latest journey start. Departures come in time order.

use std::iter::{Chain, Rev};
use std::ops::RangeInclusive;

use crate::days::Horizon;
use crate::time::{SECONDS_PER_DAY, SECONDS_PER_MINUTE};

const MINUTES_PER_DAY: i32 = SECONDS_PER_DAY / SECONDS_PER_MINUTE;
// Arrivals' starts are compared as minute << 6 | the seconds of the arrival's time: of journeys with equal minutes the
// one with the later arrival first
pub const START_SECONDS_BITS: u32 = 6;

/// The numbers of service days between two trains with which one of the departures, between these seconds, can lie
/// within these waits of one of the arrivals, between those: empty if with none.
pub fn day_shifts((first_departure, last_departure): (i32, i32), (first_arrival, last_arrival): (i32, i32),
                  min_wait: i32, max_wait: i32) -> RangeInclusive<i32> {
    let fewest = -(last_departure - first_arrival - min_wait).div_euclid(SECONDS_PER_DAY);
    let most = (last_arrival + max_wait - first_departure).div_euclid(SECONDS_PER_DAY);
    fewest..=most
}

/// The shifts in the order in which equally late journey starts are preferred: the same service day, then past midnight
/// and further on, then the earlier service days.
pub fn preferred(shifts: RangeInclusive<i32>) -> Chain<RangeInclusive<i32>, Rev<RangeInclusive<i32>>> {
    let (fewest, most) = shifts.into_inner();
    (fewest.max(0)..=most).chain((fewest..=most.min(-1)).rev())
}

/// An arrival that entered the window: where it came from, its days (moved to the departures' service day) and time.
#[derive(Clone, Copy)]
pub struct Arrival {
    pub ride: u32,
    pub position: u32,
    pub days: u64,
    pub seconds: i32,
}

const CHUNK: usize = 8;

#[derive(Default)]
pub struct Window {
    // Everything that entered, in time order; those before `first` wait too long by now
    entered: Vec<Arrival>,
    first: usize,
    // The arrivals that are the best on some day, latest start first and of equal ones the first to arrive: start, the
    // days no later start has, and place in entered. An arrival that waits too long stays without days until tidied up
    start: Vec<i32>,
    best_days: Vec<u64>,
    from: Vec<u32>,
    // How many of the station's arrivals it has seen
    next: usize,
    pub waits: Waits,
}

/// Which waits a window is for: up to so many seconds, between trains whose service days are `day_shift` apart, the
/// departures' the later one (1 for a wait past midnight), and the horizon, whose days move by as many.
#[derive(Clone, Copy, Default)]
pub struct Waits {
    pub max_seconds: i32,
    pub day_shift: i32,
    pub horizon: Horizon,
}

/// Where the choice for a departure stands: the head while it may add a day, and the first entry that may.
#[derive(Clone, Copy)]
pub struct Choice {
    head: usize,
    next: usize,
}

const NO_HEAD: usize = usize::MAX;

impl Window {
    /// An empty one with the same waits.
    pub fn anew(&self) -> Window {
        Window { waits: self.waits, ..Window::default() }
    }

    pub fn restart(&mut self) {
        self.entered.clear();
        self.start.clear();
        self.best_days.clear();
        self.from.clear();
        self.first = 0;
        self.next = 0;
    }

    /// Moves to a departure: of the arrivals, by time, those up to the latest and none that waits too long.
    pub fn move_to(&mut self, arrivals: &[(i32, Arrival)], latest_seconds: i32, departure_seconds: i32) {
        let Waits { max_seconds, day_shift, horizon } = self.waits;
        let shift_seconds = day_shift * SECONDS_PER_DAY;
        let earliest = departure_seconds - max_seconds + shift_seconds;
        self.expire(earliest);
        while let Some(&(start, mut arrival)) = arrivals.get(self.next) {
            if arrival.seconds > latest_seconds + shift_seconds {
                break;
            }
            self.next += 1;
            if arrival.seconds >= earliest {
                if day_shift != 0 {
                    arrival.days = horizon.moved(arrival.days, day_shift);
                }
                self.enter(start, arrival);
            }
        }
    }

    /// Drops the arrivals before the time.
    fn expire(&mut self, earliest_seconds: i32) {
        if self.entered.get(self.first).is_none_or(|arrival| arrival.seconds >= earliest_seconds) {
            return;
        }
        while self.entered.get(self.first).is_some_and(|arrival| arrival.seconds < earliest_seconds) {
            self.first += 1;
        }
        if self.first == self.entered.len() {
            self.start.clear();
            self.best_days.clear();
            self.from.clear();
            return;
        }
        let first = self.first as u32;
        let mut kept = 0;
        for i in 0..self.start.len() {
            let (start, days, from) = (self.start[i], self.best_days[i], self.from[i]);
            (self.start[kept], self.best_days[kept], self.from[kept]) = (start, days, from);
            // Without days it is no one's best, unless it has none at all
            let keeps = from >= first && (days != 0 || self.entered[from as usize].days == 0);
            kept += usize::from(keeps);
        }
        self.start.truncate(kept);
        self.best_days.truncate(kept);
        self.from.truncate(kept);
    }

    /// Takes in an arrival no earlier than those before: arrivals that started before it lose its days.
    fn enter(&mut self, start: i32, arrival: Arrival) {
        let mut at = 0;
        while at < self.start.len() && self.start[at] >= start {
            at += 1;
        }
        for days in &mut self.best_days[at..] {
            *days &= !arrival.days;
        }
        // The first entry behind that is left without days makes room
        let free = self.best_days[at..].iter().position(|&days| days == 0).map_or(self.start.len(), |i| at + i);
        if free == self.start.len() {
            self.start.push(0);
            self.best_days.push(0);
            self.from.push(0);
        }
        self.start.copy_within(at..free, at + 1);
        self.best_days.copy_within(at..free, at + 1);
        self.from.copy_within(at..free, at + 1);
        self.start[at] = start;
        self.best_days[at] = arrival.days;
        self.from[at] = self.entered.len() as u32;
        self.entered.push(arrival);
    }

    /// The latest start, whatever its days, and the choice for a departure.
    pub fn choose(&self) -> (i32, Choice) {
        let Some(&latest) = self.start.first() else { return (i32::MIN, Choice { head: NO_HEAD, next: 0 }) };
        let head = self.start.iter().take_while(|&&start| start == latest).count() - 1;
        (latest, Choice { head, next: 0 })
    }

    /// A start of one of its arrivals as a minute on the departures' clock, without the seconds it is compared by.
    #[inline(always)]
    pub fn minute_on_departures_clock(&self, start: i32) -> i32 {
        (start >> START_SECONDS_BITS) - self.waits.day_shift * MINUTES_PER_DAY
    }

    /// The arrival to board from for these days, among those asked for before: of the latest starts the last one if it
    /// runs on one, else the first one that is the best on one. Its start and itself.
    pub fn best_for(&self, choice: &mut Choice, wanted: u64) -> Option<(i32, &Arrival)> {
        if choice.head != NO_HEAD {
            let arrival = &self.entered[self.from[choice.head] as usize];
            if arrival.days & wanted != 0 {
                return Some((self.start[choice.head], arrival));
            }
            choice.head = NO_HEAD;
        }
        let days = &self.best_days[choice.next..];
        let chunks = days.chunks(CHUNK);
        let skipped = chunks.take_while(|chunk| chunk.iter().fold(0, |any, days| any | days & wanted) == 0).count();
        let from = (skipped * CHUNK).min(days.len());
        choice.next += from + days[from..].iter().take_while(|&&days| days & wanted == 0).count();
        let at = *self.from.get(choice.next)?;
        Some((self.start[choice.next], &self.entered[at as usize]))
    }
}
