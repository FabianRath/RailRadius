//! A sliding window over one station's arrivals for departures fed in time order: among the arrivals whose wait lies in
//! the min/max wait and that add a day the departure needs, the one with the latest journey start. A window for waits
//! past midnight counts arrivals a day later and moves their days a day forward. It lists only the arrivals that are
//! the best on some day, so one pass over the list answers all of a departure's days.

use crate::days::Horizon;
use crate::time::SECONDS_PER_DAY;

/// A station's arrivals sorted by arrival time: arrival seconds, journey start seconds and day mask.
#[derive(Default)]
pub struct Arrivals {
    pub arrival_seconds: Vec<i32>,
    pub start_seconds: Vec<i32>,
    pub days: Vec<u64>,
}

/// An arrival in the wait range that some day's departure would board from.
#[derive(Clone, Copy)]
struct Entry {
    position: usize,
    arrival_seconds: i32,
    start_seconds: i32,
    // Its days, moved the window's extra days forward
    days: u64,
    // Those of them on which no later arrival starts later: one that does also stays in range longer
    best_days: u64,
}

/// Kept from station to station, so that its list is allocated once.
pub struct TransferWindow {
    // By falling start, the first of equal starts ahead
    entries: Vec<Entry>,
    extra_days: u32,
    horizon: Horizon,
    shift_seconds: i32,
    min_wait_seconds: i32,
    max_wait_seconds: i32,
    next_arrival: usize,
    // No entry arrives earlier
    earliest_entry_seconds: i32,
    // For the departure moved to: the head while it may still add a day, and the first entry that may
    head: Option<usize>,
    next_entry: usize,
}

impl TransferWindow {
    pub fn new(extra_days: u32, horizon: Horizon, min_wait_seconds: i32, max_wait_seconds: i32) -> Self {
        TransferWindow {
            entries: Vec::new(),
            extra_days,
            horizon,
            shift_seconds: -(extra_days as i32) * SECONDS_PER_DAY,
            min_wait_seconds,
            max_wait_seconds,
            next_arrival: 0,
            earliest_entry_seconds: i32::MAX,
            head: None,
            next_entry: 0,
        }
    }

    /// Starts over, for another station's arrivals.
    pub fn restart(&mut self) {
        self.entries.clear();
        self.next_arrival = 0;
        self.earliest_entry_seconds = i32::MAX;
    }

    /// Moves the window to the departure. Answers the position of its head: the arrival in the wait range with the
    /// latest journey start, the last of equal ones, whatever its days; None if the range is empty.
    pub fn move_to(&mut self, arrivals: &Arrivals, departure_seconds: i32) -> Option<usize> {
        let latest_arrival = departure_seconds - self.min_wait_seconds - self.shift_seconds;
        let earliest_arrival = departure_seconds - self.max_wait_seconds - self.shift_seconds;
        while let Some(&arrival) = arrivals.arrival_seconds.get(self.next_arrival) {
            if arrival > latest_arrival {
                break;
            }
            if arrival >= earliest_arrival {
                self.enter(arrivals, self.next_arrival);
            }
            self.next_arrival += 1;
        }
        if self.earliest_entry_seconds < earliest_arrival {
            self.entries.retain(|entry| entry.arrival_seconds >= earliest_arrival);
            self.earliest_entry_seconds =
                self.entries.iter().map(|entry| entry.arrival_seconds).min().unwrap_or(i32::MAX);
        }
        self.next_entry = 0;
        let latest_start = self.entries.first().map(|entry| entry.start_seconds);
        let equal_starts = self.entries.iter().take_while(|entry| Some(entry.start_seconds) == latest_start).count();
        self.head = equal_starts.checked_sub(1);
        self.head.map(|head| self.entries[head].position)
    }

    /// Position of the best arrival for the departure moved to that runs on one of the wanted days, None if none: the
    /// head if it does, else the latest start, the first of equal ones. After a move, each call's wanted days are
    /// among those of the call before.
    pub fn best_for(&mut self, wanted: u64) -> Option<usize> {
        self.head = self.head.filter(|&head| self.entries[head].days & wanted != 0);
        if let Some(head) = self.head {
            return Some(self.entries[head].position);
        }
        while let Some(entry) = self.entries.get(self.next_entry) {
            if entry.best_days & wanted != 0 {
                return Some(entry.position);
            }
            self.next_entry += 1;
        }
        None
    }

    /// Takes in the arrival, which arrives no earlier than every entry: those that start before it lose its days, and
    /// go if none is left. It enters even without days, as the head is the latest start whatever its days.
    fn enter(&mut self, arrivals: &Arrivals, position: usize) {
        let days = self.horizon.moved_forward(arrivals.days[position], self.extra_days);
        let (arrival_seconds, start_seconds) = (arrivals.arrival_seconds[position], arrivals.start_seconds[position]);
        let from = self.entries.partition_point(|entry| entry.start_seconds >= start_seconds);
        let mut kept = from;
        for i in from..self.entries.len() {
            let mut entry = self.entries[i];
            entry.best_days &= !days;
            if entry.best_days != 0 {
                self.entries[kept] = entry;
                kept += 1;
            }
        }
        self.entries.truncate(kept);
        self.entries.insert(from, Entry { position, arrival_seconds, start_seconds, days, best_days: days });
        self.earliest_entry_seconds = self.earliest_entry_seconds.min(arrival_seconds);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::search::random::Random;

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

    fn arrivals(arrival_seconds: &[i32], start_seconds: &[i32], days: &[u64]) -> Arrivals {
        Arrivals {
            arrival_seconds: arrival_seconds.to_vec(),
            start_seconds: start_seconds.to_vec(),
            days: days.to_vec(),
        }
    }

    fn window() -> TransferWindow {
        TransferWindow::new(0, Horizon::FourWeeks, 0, MAX_WAIT_SECONDS)
    }

    fn best_on_monday(arrivals: &Arrivals) -> Option<usize> {
        let mut window = window();
        window.move_to(arrivals, DEPARTURE_SECONDS);
        window.best_for(MONDAY)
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

    fn in_range(arrivals: &Arrivals, departure_seconds: i32) -> impl DoubleEndedIterator<Item = usize> + '_ {
        let range = departure_seconds - MAX_WAIT_SECONDS..=departure_seconds;
        (0..arrivals.days.len()).filter(move |&i| range.contains(&arrivals.arrival_seconds[i]))
    }

    /// The arrival in the wait range with the latest start, the last of equal ones.
    fn latest_start(arrivals: &Arrivals, departure_seconds: i32) -> Option<usize> {
        in_range(arrivals, departure_seconds).max_by_key(|&i| arrivals.start_seconds[i])
    }

    /// The answer as the search semantics contract states it: the arrival in the wait range with the latest start,
    /// the last of equal ones, if it adds the day; else, of those that add it, the latest start, the first of equal
    /// ones.
    fn full_scan(arrivals: &Arrivals, departure_seconds: i32, wanted: u64) -> Option<usize> {
        let adds_day = |&i: &usize| arrivals.days[i] & wanted != 0;
        let first_of_latest = || {
            in_range(arrivals, departure_seconds).filter(adds_day).rev().max_by_key(|&i| arrivals.start_seconds[i])
        };
        latest_start(arrivals, departure_seconds).filter(adds_day).or_else(first_of_latest)
    }

    // The departure runs on Monday. Arrival 2 starts latest but runs on Tuesday only; of the Monday arrivals, 0 and 3
    // start equally late and 1 later than both: the fallback must still pick 1
    #[test]
    fn the_latest_starting_arrival_that_adds_the_day_is_chosen_when_the_best_lacks_it() {
        let arrivals = arrivals(&[100, 200, 300, 350], &[100, 150, 250, 100], &[MONDAY, MONDAY, TUESDAY, MONDAY]);
        assert_eq!(best_on_monday(&arrivals), Some(1));
    }

    // Arrivals 0 and 3 start equally late and run on Monday, 2 starts later on Tuesday only: of equal starts the first
    // wins
    #[test]
    fn the_first_of_equally_late_starting_arrivals_that_add_the_day_is_chosen() {
        let arrivals = arrivals(&[100, 200, 300, 350], &[100, 90, 250, 100], &[MONDAY, MONDAY, TUESDAY, MONDAY]);
        assert_eq!(best_on_monday(&arrivals), Some(0));
    }

    #[test]
    fn no_arrival_is_chosen_when_none_adds_the_day() {
        let arrivals = arrivals(&[100, 200], &[100, 150], &[TUESDAY, TUESDAY]);
        assert_eq!(best_on_monday(&arrivals), None);
    }

    #[test]
    fn random_windows_choose_what_a_full_scan_chooses() {
        let mut random = Random(SEED);
        for window_index in 0..RANDOM_WINDOWS {
            let arrivals = random_arrivals(&mut random, RANDOM_DAY_BITS);
            let mut transfer_window = window();
            for departure in random.sorted(RANDOM_DEPARTURES, RANDOM_SPAN_SECONDS) {
                let wanted = 1 + random.below((1 << RANDOM_DAY_BITS) - 1);
                assert_eq!(transfer_window.move_to(&arrivals, departure), latest_start(&arrivals, departure));
                assert_eq!(transfer_window.best_for(wanted), full_scan(&arrivals, departure, wanted),
                           "window {window_index}, departure {departure}");
            }
        }
    }

    // As the boarding asks: again for the days its answers left out, until none is left or no arrival adds one
    #[test]
    fn random_repeated_asks_for_the_days_left_choose_what_a_full_scan_chooses() {
        let mut random = Random(SEED);
        for window_index in 0..RANDOM_WINDOWS {
            let arrivals = random_arrivals(&mut random, REPEAT_DAY_BITS);
            let mut transfer_window = window();
            for departure in random.sorted(RANDOM_DEPARTURES, RANDOM_SPAN_SECONDS) {
                let mut wanted = 1 + random.below((1 << REPEAT_DAY_BITS) - 1);
                transfer_window.move_to(&arrivals, departure);
                while wanted != 0 {
                    let expected = full_scan(&arrivals, departure, wanted);
                    assert_eq!(transfer_window.best_for(wanted), expected,
                               "window {window_index}, departure {departure}, wanted {wanted}");
                    let Some(chosen) = expected else { break };
                    wanted &= !arrivals.days[chosen];
                }
            }
        }
    }
}
