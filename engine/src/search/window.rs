//! A sliding window over one station's arrivals for departures fed in time order: among the arrivals whose wait lies in
//! the min/max wait and that add a day the departure needs, the one with the latest journey start. A window for waits
//! past midnight counts arrivals a day later and moves their days a day forward. When the queue's best arrival adds no
//! day, per-day queues answer.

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

#[cfg(test)]
mod tests {
    use super::*;

    const MONDAY: u64 = 1;
    const TUESDAY: u64 = 2;
    const DEPARTURE_SECONDS: i32 = 400;
    const MAX_WAIT_SECONDS: i32 = 1000;
    const SEED: u64 = 39;
    const RANDOM_WINDOWS: usize = 200;
    // Dense enough for many arrivals within one wait range
    const RANDOM_ARRIVALS: usize = 300;
    const RANDOM_DEPARTURES: usize = 300;
    const RANDOM_SPAN_SECONDS: u64 = 4_000;
    const RANDOM_LONGEST_JOURNEY_SECONDS: u64 = 2_000;
    // Few distinct starts make equal starts common; three day bits make arrivals that lack the day common
    const RANDOM_START_STEP_SECONDS: u64 = 60;
    const RANDOM_DAY_BITS: u32 = 3;
    // More day bits make a departure ask again for the days left after its first answers (#82)
    const REPEAT_DAY_BITS: u32 = 6;

    /// A xorshift generator: the same numbers on every run, without a crate.
    struct Random(u64);

    impl Random {
        fn below(&mut self, bound: u64) -> u64 {
            self.0 ^= self.0 << 13;
            self.0 ^= self.0 >> 7;
            self.0 ^= self.0 << 17;
            self.0 % bound
        }

        fn sorted(&mut self, count: usize, bound: u64) -> Vec<i32> {
            let mut values: Vec<i32> = (0..count).map(|_| self.below(bound) as i32).collect();
            values.sort_unstable();
            values
        }
    }

    fn arrivals(arrival_seconds: &[i32], start_seconds: &[i32], days: &[u64]) -> Arrivals {
        Arrivals {
            arrival_seconds: arrival_seconds.to_vec(),
            start_seconds: start_seconds.to_vec(),
            days: days.to_vec(),
        }
    }

    fn window(arrivals: &Arrivals) -> TransferWindow {
        TransferWindow::new(arrivals.days.len(), 0, Horizon::FourWeeks, 0, MAX_WAIT_SECONDS)
    }

    fn random_arrivals(random: &mut Random, day_bits: u32) -> Arrivals {
        let arrival_seconds = random.sorted(RANDOM_ARRIVALS, RANDOM_SPAN_SECONDS);
        let mut start_seconds = Vec::new();
        let mut days = Vec::new();
        for &arrival in &arrival_seconds {
            let journey_steps = random.below(RANDOM_LONGEST_JOURNEY_SECONDS / RANDOM_START_STEP_SECONDS) as i32;
            let step = RANDOM_START_STEP_SECONDS as i32;
            start_seconds.push(arrival / step * step - journey_steps * step);
            days.push(random.below(1 << day_bits));
        }
        Arrivals { arrival_seconds, start_seconds, days }
    }

    /// The answer as the search semantics contract states it: the arrival in the wait range with the latest start,
    /// the last of equal ones, if it adds the day; else, of those that add it, the latest start, the first of equal
    /// ones.
    fn full_scan(arrivals: &Arrivals, departure_seconds: i32, wanted: u64) -> Option<usize> {
        let (mut latest, mut best): (Option<usize>, Option<usize>) = (None, None);
        for i in 0..arrivals.days.len() {
            let arrival = arrivals.arrival_seconds[i];
            if arrival > departure_seconds || arrival < departure_seconds - MAX_WAIT_SECONDS {
                continue;
            }
            let start = arrivals.start_seconds[i];
            if latest.is_none_or(|latest| start >= arrivals.start_seconds[latest]) {
                latest = Some(i);
            }
            if arrivals.days[i] & wanted != 0 && best.is_none_or(|best| start > arrivals.start_seconds[best]) {
                best = Some(i);
            }
        }
        latest.filter(|&latest| arrivals.days[latest] & wanted != 0).or(best)
    }

    // The departure runs on Monday. Arrival 2 starts latest but runs on Tuesday only; of the Monday arrivals, 0 and 3
    // start equally late and 1 later than both: the fallback must still pick 1
    #[test]
    fn the_latest_starting_arrival_that_adds_the_day_is_chosen_when_the_best_lacks_it() {
        let arrivals = arrivals(&[100, 200, 300, 350], &[100, 150, 250, 100], &[MONDAY, MONDAY, TUESDAY, MONDAY]);
        assert_eq!(window(&arrivals).best_for(&arrivals, DEPARTURE_SECONDS, MONDAY, 0), Some(1));
    }

    // Arrivals 0 and 3 start equally late and run on Monday, 2 starts later on Tuesday only: of equal starts the first
    // wins, though only the later one is still in the window's queue
    #[test]
    fn the_first_of_equally_late_starting_arrivals_that_add_the_day_is_chosen() {
        let arrivals = arrivals(&[100, 200, 300, 350], &[100, 90, 250, 100], &[MONDAY, MONDAY, TUESDAY, MONDAY]);
        assert_eq!(window(&arrivals).best_for(&arrivals, DEPARTURE_SECONDS, MONDAY, 0), Some(0));
    }

    #[test]
    fn no_arrival_is_chosen_when_none_adds_the_day() {
        let arrivals = arrivals(&[100, 200], &[100, 150], &[TUESDAY, TUESDAY]);
        assert_eq!(window(&arrivals).best_for(&arrivals, DEPARTURE_SECONDS, MONDAY, 0), None);
    }

    #[test]
    fn random_windows_choose_what_a_full_scan_chooses() {
        let mut random = Random(SEED);
        for window_index in 0..RANDOM_WINDOWS {
            let arrivals = random_arrivals(&mut random, RANDOM_DAY_BITS);
            let mut transfer_window = window(&arrivals);
            for departure in random.sorted(RANDOM_DEPARTURES, RANDOM_SPAN_SECONDS) {
                let wanted = 1 + random.below((1 << RANDOM_DAY_BITS) - 1);
                assert_eq!(transfer_window.best_for(&arrivals, departure, wanted, 0),
                           full_scan(&arrivals, departure, wanted), "window {window_index}, departure {departure}");
            }
        }
    }

    // As the boarding asks: again for the days its answers left out, until none is left or no arrival adds one
    #[test]
    fn random_repeated_asks_for_the_days_left_choose_what_a_full_scan_chooses() {
        let mut random = Random(SEED);
        for window_index in 0..RANDOM_WINDOWS {
            let arrivals = random_arrivals(&mut random, REPEAT_DAY_BITS);
            let mut transfer_window = window(&arrivals);
            for departure in random.sorted(RANDOM_DEPARTURES, RANDOM_SPAN_SECONDS) {
                let trip_days = 1 + random.below((1 << REPEAT_DAY_BITS) - 1);
                let mut served = 0;
                while trip_days & !served != 0 {
                    let expected = full_scan(&arrivals, departure, trip_days & !served);
                    assert_eq!(transfer_window.best_for(&arrivals, departure, trip_days, served), expected,
                               "window {window_index}, departure {departure}, served {served}");
                    let Some(chosen) = expected else { break };
                    served |= trip_days & arrivals.days[chosen];
                }
            }
        }
    }
}
