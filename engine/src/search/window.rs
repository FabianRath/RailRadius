//! A sliding window over one station's arrivals for departures fed in time order (Java's `TransferWindowInts` and
//! `DayQueues`): among the arrivals whose wait lies in the min/max wait and that add a day the departure needs, the
//! one with the latest journey start. A window for waits past midnight counts arrivals a day later and moves their
//! days a day forward. When the queue's best arrival adds no day, per-day queues answer.

use crate::days::{BitIter, Horizon};
use crate::time::SECONDS_PER_DAY;

/// A station's arrivals sorted by arrival time: arrival seconds, journey start seconds and day mask.
pub struct Arrivals {
    pub arrival_seconds: Vec<i32>,
    pub start_seconds: Vec<i32>,
    pub days: Vec<u64>,
}

pub struct TransferWindow {
    queue: Vec<usize>,
    extra_days: u32,
    horizon: Horizon,
    shift_seconds: i32,
    min_wait_seconds: i32,
    max_wait_seconds: i32,
    head: usize,
    next_arrival: usize,
    day_queues: Option<DayQueues>,
}

impl TransferWindow {
    pub fn new(count: usize, extra_days: u32, horizon: Horizon, min_wait_seconds: i32, max_wait_seconds: i32) -> Self {
        TransferWindow {
            queue: Vec::with_capacity(count),
            extra_days,
            horizon,
            shift_seconds: -(extra_days as i32) * SECONDS_PER_DAY,
            min_wait_seconds,
            max_wait_seconds,
            head: 0,
            next_arrival: 0,
            day_queues: None,
        }
    }

    /// Position of the best arrival for the departure whose days, moved the window's extra days forward, hold a day of
    /// `next_trip_days` that `served` lacks; None if none.
    pub fn best_for(&mut self, arrivals: &Arrivals, departure_seconds: i32, next_trip_days: u64, served: u64)
                    -> Option<usize> {
        let head = self.head_for(arrivals, departure_seconds)?;
        let earliest_arrival = departure_seconds - self.max_wait_seconds - self.shift_seconds;
        let wanted = next_trip_days & !served;
        if self.horizon.moved_forward(arrivals.days[head], self.extra_days) & wanted != 0 {
            return Some(head);
        }
        let (extra_days, horizon, end) = (self.extra_days, self.horizon, self.next_arrival);
        self.day_queues
            .get_or_insert_with(|| DayQueues::new(extra_days, horizon))
            .best(arrivals, earliest_arrival, end, wanted)
    }

    /// Position of the arrival in the wait range with the latest journey start, whatever its days; None if the range
    /// is empty.
    pub fn head_for(&mut self, arrivals: &Arrivals, departure_seconds: i32) -> Option<usize> {
        let latest_arrival = departure_seconds - self.min_wait_seconds - self.shift_seconds;
        let (arrival_seconds, start_seconds) = (&arrivals.arrival_seconds, &arrivals.start_seconds);
        while self.next_arrival < arrival_seconds.len() && arrival_seconds[self.next_arrival] <= latest_arrival {
            let start = start_seconds[self.next_arrival];
            while self.queue.len() > self.head && start_seconds[*self.queue.last().unwrap()] <= start {
                self.queue.pop();
            }
            self.queue.push(self.next_arrival);
            self.next_arrival += 1;
        }
        let earliest_arrival = departure_seconds - self.max_wait_seconds - self.shift_seconds;
        while self.queue.len() > self.head && arrival_seconds[self.queue[self.head]] < earliest_arrival {
            self.head += 1;
        }
        self.queue.get(self.head).copied()
    }
}

/// One queue per day bit over a window's arrivals: those in range that run on that day, by falling start, the
/// first of equal starts ahead.
struct DayQueues {
    extra_days: u32,
    horizon: Horizon,
    queues: Vec<Vec<usize>>,
    heads: [usize; 64],
    // A bit per day whose queue may hold an arrival
    queued: u64,
    next_arrival: usize,
}

impl DayQueues {
    fn new(extra_days: u32, horizon: Horizon) -> Self {
        DayQueues { extra_days, horizon, queues: vec![Vec::new(); 64], heads: [0; 64], queued: 0, next_arrival: 0 }
    }

    /// Position of the arrival before `end_arrival` and from the earliest arrival time on with the latest start that
    /// runs on one of the days, the first of equal ones.
    fn best(&mut self, arrivals: &Arrivals, earliest_arrival: i32, end_arrival: usize, days: u64) -> Option<usize> {
        self.queue_up_to(arrivals, earliest_arrival, end_arrival);
        let mut best: Option<usize> = None;
        let mut best_start = i32::MIN;
        for day in BitIter(days & self.queued) {
            let day = day as usize;
            let queue = &self.queues[day];
            let mut head = self.heads[day];
            while head < queue.len() && arrivals.arrival_seconds[queue[head]] < earliest_arrival {
                head += 1;
            }
            self.heads[day] = head;
            if head == queue.len() {
                self.queued &= !(1 << day);
                continue;
            }
            let position = queue[head];
            let start = arrivals.start_seconds[position];
            if start > best_start || (start == best_start && best.is_some_and(|best| position < best)) {
                best = Some(position);
                best_start = start;
            }
        }
        best
    }

    /// Queues the arrivals before `end_arrival` not yet queued, skipping those already out of range.
    fn queue_up_to(&mut self, arrivals: &Arrivals, earliest_arrival: i32, end_arrival: usize) {
        while self.next_arrival < end_arrival && arrivals.arrival_seconds[self.next_arrival] < earliest_arrival {
            self.next_arrival += 1;
        }
        while self.next_arrival < end_arrival {
            let arrival_days = self.horizon.moved_forward(arrivals.days[self.next_arrival], self.extra_days);
            for day in BitIter(arrival_days) {
                self.push(arrivals, day as usize, self.next_arrival);
            }
            self.next_arrival += 1;
        }
    }

    /// Equal starts stay queued: the earlier one wins while in range, the later one after it has left.
    fn push(&mut self, arrivals: &Arrivals, day: usize, position: usize) {
        let head = self.heads[day];
        let queue = &mut self.queues[day];
        let start = arrivals.start_seconds[position];
        while queue.len() > head && arrivals.start_seconds[*queue.last().unwrap()] < start {
            queue.pop();
        }
        queue.push(position);
        self.queued |= 1 << day;
    }
}
