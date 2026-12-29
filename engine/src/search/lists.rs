//! The stations' departures and arrivals in time order, six bytes each: which stop of which trip, and when.

use std::ops::Range;

use crate::time::SECONDS_PER_MINUTE;

// A place is its trip << STOP_BITS | its stop
const STOP_BITS: u32 = 7;
pub const MAX_STOPS: usize = 1 << STOP_BITS;
// A list holds an event in six bytes: in `packed` its place and the low 5 bits of its second, in `time` its minute,
// the second's 6th bit and a mark of two bits. The mark says whether another event has its station and second: 0 none,
// IN_LIST one in the list, SHADOWED maybe one that is not; OFF_CLOCK stands for that too and also says that the event's
// minutes are off its trip's
const LOW_BITS: u32 = 5;
const LOW: u32 = (1 << LOW_BITS) - 1;
pub const MAX_TRIPS: usize = 1 << (u32::BITS - LOW_BITS - STOP_BITS);
const FLAG_BITS: u32 = 2;
const HALF_BITS: u32 = 1;
const MAX_MINUTE: u32 = (1 << (u16::BITS - HALF_BITS - FLAG_BITS)) - 1;
const FLAGS: u16 = (1 << FLAG_BITS) - 1;
const IN_LIST: u16 = 1;
const SHADOWED: u16 = 2;
pub const OFF_CLOCK: u16 = 3;

/// A time without its low bits, as the lists order events by first.
fn half_minute(seconds: i32) -> i32 {
    seconds.div_euclid(SECONDS_PER_MINUTE) << HALF_BITS | seconds.rem_euclid(SECONDS_PER_MINUTE) >> LOW_BITS
}

pub fn trip_of(place: u32) -> usize {
    (place >> STOP_BITS) as usize
}

pub fn stop_of(place: u32) -> usize {
    (place & ((1 << STOP_BITS) - 1)) as usize
}

pub fn place(trip: usize, stop: usize) -> u32 {
    (trip as u32) << STOP_BITS | stop as u32
}

/// A station-wise list of events by second; in the ridden lists, those of a second are by place.
#[derive(Default)]
pub struct EventList {
    pub start: Vec<u32>,
    packed: Vec<u32>,
    time: Vec<u16>,
}

/// An event only twins need: a departure or arrival that is not ridden, at the time of one that is.
pub struct Shadow {
    pub station: u32,
    pub seconds: i32,
    pub place: u32,
}

impl EventList {
    /// A list whose starts are counts yet, each station's in the place after it.
    pub fn counting(station_count: usize) -> EventList {
        EventList { start: vec![0; station_count + 1], ..EventList::default() }
    }

    /// The events by station and second, equal ones in no particular order; None if a time does not fit.
    pub fn of(station_count: usize, events: Vec<Shadow>) -> Option<EventList> {
        let mut list = EventList::counting(station_count);
        events.iter().for_each(|event| list.start[event.station as usize + 1] += 1);
        let mut next = list.allocate();
        for event in &events {
            list.put(&mut next, event.station as usize, event.place, event.seconds, 0)?;
        }
        drop(events);
        list.sort();
        Some(list)
    }

    pub fn len(&self) -> usize {
        self.packed.len()
    }

    #[inline(always)]
    pub fn place(&self, position: usize) -> u32 {
        self.packed[position] >> LOW_BITS
    }

    #[inline(always)]
    pub fn places(&self, range: Range<usize>) -> impl Iterator<Item = u32> {
        self.packed[range].iter().map(|packed| packed >> LOW_BITS)
    }

    #[inline(always)]
    pub fn seconds(&self, position: usize) -> i32 {
        let high = i32::from(self.time[position] >> FLAG_BITS & 1) << LOW_BITS;
        self.minute(position) * SECONDS_PER_MINUTE + high + (self.packed[position] & LOW) as i32
    }

    #[inline(always)]
    pub fn minute(&self, position: usize) -> i32 {
        i32::from(self.time[position] >> (HALF_BITS + FLAG_BITS))
    }

    /// Whether the event's minutes on its trip are off the clock's.
    pub fn off_clock(&self, position: usize) -> bool {
        self.time[position] & FLAGS == OFF_CLOCK
    }

    /// Whether another event may have its station and second.
    pub fn may_have_twin(&self, position: usize) -> bool {
        self.time[position] & FLAGS >= IN_LIST
    }

    /// Whether one that is not in the list may.
    pub fn may_have_shadow(&self, position: usize) -> bool {
        self.time[position] & FLAGS >= SHADOWED
    }

    /// Marks the station's events at the second as shadowed, if there are any.
    pub fn shadow(&mut self, station: usize, seconds: i32) -> bool {
        let events = self.at(station, seconds);
        for time in &mut self.time[events.clone()] {
            *time = *time & !FLAGS | (*time & FLAGS).max(SHADOWED);
        }
        !events.is_empty()
    }

    pub fn range(&self, station: usize) -> Range<usize> {
        self.start[station] as usize..self.start[station + 1] as usize
    }

    /// The station's first position at or after the time.
    pub fn first_at(&self, station: usize, seconds: i32) -> usize {
        let range = self.range(station);
        let half_minute = half_minute(seconds);
        let mut position =
            range.start + self.time[range.clone()].partition_point(|&time| i32::from(time >> FLAG_BITS) < half_minute);
        while position < range.end && self.seconds(position) < seconds {
            position += 1;
        }
        position
    }

    /// The station's positions at the second.
    pub fn at(&self, station: usize, seconds: i32) -> Range<usize> {
        let from = self.first_at(station, seconds);
        let count = (from..self.range(station).end).take_while(|&position| self.seconds(position) == seconds).count();
        from..from + count
    }

    /// The station's positions with the second of this one, by rising place.
    pub fn same_time(&self, station: usize, position: usize) -> Range<usize> {
        let seconds = self.seconds(position);
        let range = self.range(station);
        let (mut from, mut to) = (position, position + 1);
        while from > range.start && self.seconds(from - 1) == seconds {
            from -= 1;
        }
        while to < range.end && self.seconds(to) == seconds {
            to += 1;
        }
        from..to
    }

    /// Makes the counts starts and room for the events; answers where each station's next one goes.
    pub fn allocate(&mut self) -> Vec<u32> {
        for station in 1..self.start.len() {
            self.start[station] += self.start[station - 1];
        }
        let count = self.start[self.start.len() - 1] as usize;
        self.packed = vec![0; count];
        self.time = vec![0; count];
        self.start.clone()
    }

    /// Puts an event in its station's next place; None if its time does not fit.
    #[inline(always)]
    pub fn put(&mut self, next: &mut [u32], station: usize, place: u32, seconds: i32, flag: u16) -> Option<()> {
        let position = next[station] as usize;
        next[station] += 1;
        // A missing time is negative
        if seconds < 0 || seconds / SECONDS_PER_MINUTE > MAX_MINUTE as i32 {
            return None;
        }
        self.packed[position] = place << LOW_BITS | (seconds % SECONDS_PER_MINUTE) as u32 & LOW;
        self.time[position] = (half_minute(seconds) as u16) << FLAG_BITS | flag;
        Some(())
    }

    /// Each station's events by second. Those of the ridden lists, put in the order of their places, keep it where
    /// their seconds are equal.
    pub fn sort(&mut self) {
        let longest = self.start.windows(2).map(|range| (range[1] - range[0]) as usize).max().unwrap_or(0);
        let mut room = (vec![0u64; longest], vec![0u64; longest]);
        for station in 0..self.start.len() - 1 {
            let range = self.range(station);
            sort_station(&mut self.packed[range.clone()], &mut self.time[range], &mut room);
        }
    }
}

// Fewer events are sorted by comparing them
const FEW_EVENTS: usize = if cfg!(test) { 3 } else { 96 };
const DIGIT_BITS: u32 = 7;
const DIGITS: usize = 1 << DIGIT_BITS;
// A sort key has the half minute, the rest of the second, the place and the flags from the top
const PLACE_BITS: u32 = u32::BITS - LOW_BITS;
const SECOND_SHIFT: u32 = PLACE_BITS + FLAG_BITS;
const MINUTE_SHIFT: u32 = SECOND_SHIFT + LOW_BITS;

/// Sorts a station's events, and marks those at the same second. Not inlined: the browser compiles a function well only
/// once it is called again and again.
#[inline(never)]
fn sort_station(packed: &mut [u32], time: &mut [u16], (keys, sorted): &mut (Vec<u64>, Vec<u64>)) {
    let count = packed.len();
    let (mut keys, mut sorted) = (&mut keys[..count], &mut sorted[..count]);
    let mut any_second = 0;
    for ((key, &packed), &time) in keys.iter_mut().zip(&*packed).zip(&*time) {
        any_second |= packed & LOW;
        *key = u64::from(time >> FLAG_BITS) << MINUTE_SHIFT | u64::from(packed & LOW) << SECOND_SHIFT
            | u64::from(packed >> LOW_BITS) << FLAG_BITS | u64::from(time & FLAGS);
    }
    if count < FEW_EVENTS {
        keys.sort_unstable();
    } else {
        for shift in [SECOND_SHIFT, MINUTE_SHIFT, MINUTE_SHIFT + DIGIT_BITS] {
            if shift == SECOND_SHIFT && any_second == 0 {
                continue;
            }
            // The second's digit takes in two bits of the minute too, which the minute's passes sort anyway
            let digit = |key: u64| (key >> shift) as usize & (DIGITS - 1);
            let mut next = [0u32; DIGITS];
            keys.iter().for_each(|&key| next[digit(key)] += 1);
            let mut before = 0;
            for next in &mut next {
                before += std::mem::replace(next, before);
            }
            for &key in &*keys {
                let next = &mut next[digit(key)];
                sorted[*next as usize] = key;
                *next += 1;
            }
            std::mem::swap(&mut keys, &mut sorted);
        }
    }
    let mut before = u64::MAX;
    for (i, &key) in keys.iter().enumerate() {
        packed[i] = ((key >> FLAG_BITS) as u32) << LOW_BITS | (key >> SECOND_SHIFT) as u32 & LOW;
        time[i] = ((key >> MINUTE_SHIFT) as u16) << FLAG_BITS | key as u16 & FLAGS;
        if key >> SECOND_SHIFT == before {
            for time in &mut time[i - 1..=i] {
                *time = *time & !FLAGS | (*time & FLAGS).max(IN_LIST);
            }
        }
        before = key >> SECOND_SHIFT;
    }
}
