//! The exact days on which a journey runs (as the server's `JourneyRunningDays` works them out for a result). The
//! search keeps a journey's days as bits of its horizon; the dates are worked out here, twin trips' days added, for
//! the journeys a station chooses among and for the journeys shown.

use std::collections::HashMap;

use super::arena::{LabelArena, NONE, UNKNOWN_DAYS};
use super::parallel::Workers;
use crate::days::{DaysInterner, HORIZON_ALL, Horizon, ServiceDays};
use crate::store::Store;

/// The days, counted from the first train's service day, on which every ride so far runs; `day_shift` is how many
/// days after the first train the last ride runs, `arrival_seconds` when it arrives.
#[derive(Clone)]
pub struct SoFar {
    pub days: ServiceDays,
    pub day_shift: i32,
    arrival_seconds: i32,
    start: bool,
}

impl SoFar {
    pub fn start() -> SoFar {
        SoFar { days: ServiceDays::every_day(), day_shift: 0, arrival_seconds: 0, start: true }
    }

    /// The journey's days after one more ride. A ride boarded at an earlier clock time than the previous one arrived
    /// runs a day later. The first train's days from today on, within the horizon, set the journey's dates (B31).
    pub fn with_ride(&self, store: &Store, board_event: usize, alight_event: usize, today: i32, horizon: Horizon)
                     -> SoFar {
        let day_shift = day_shift_after(self.day_shift, self.arrival_seconds, store.departure_seconds(board_event));
        let ride_days = store.ride_days(board_event, alight_event);
        let days = if self.start { horizon.upcoming(&ride_days, today) } else { ride_days };
        SoFar {
            days: self.days.intersect(&days, day_shift),
            day_shift,
            arrival_seconds: store.arrival_seconds(alight_event),
            start: false,
        }
    }
}

/// How many days after the first train a ride runs, from the ride before it.
fn day_shift_after(day_shift: i32, arrival_seconds: i32, departure_seconds: i32) -> i32 {
    if departure_seconds < arrival_seconds { day_shift + 1 } else { day_shift }
}

const QUEUED: i32 = -2;
// A memo is the index of the interned days or dates << DAY_SHIFT_BITS | the day shift
const DAY_SHIFT_BITS: u32 = 7;
const DAY_SHIFT_MASK: i32 = (1 << DAY_SHIFT_BITS) - 1;

/// Per label the days of its journey, worked out once. Candidates ask first ([`Self::request`]), which also queues
/// every earlier ride of theirs with unknown days; [`Self::resolve`] works them out by ascending transfers.
///
/// Within four weeks they are a word, a bit per date from today on: a journey's first train runs on one of the 28 days,
/// and its later ones at most a day per change later. Else they are interned per search.
#[derive(Default)]
pub struct LabelDays {
    queued_by_transfers: Vec<Vec<i32>>,
    // The day patterns' dates from today on, within four weeks
    pattern_dates: Option<Vec<u64>>,
    dates: Vec<u64>,
    interned: DaysInterner,
}

impl LabelDays {
    /// Starts over, given the day patterns' dates from today on if the search looks four weeks ahead and no trip it
    /// can ride runs on every day: a journey that starts with one counts days beyond the four weeks.
    pub fn start_search(&mut self, pattern_dates: Option<Vec<u64>>) {
        self.pattern_dates = pattern_dates;
        self.dates.clear();
        self.interned = DaysInterner::default();
        self.queued_by_transfers.iter_mut().for_each(Vec::clear);
    }

    /// Whether every journey runs only on days of the four weeks.
    pub fn within_four_weeks(&self) -> bool {
        self.pattern_dates.is_some()
    }

    pub fn request(&mut self, label: i32, labels: &mut LabelArena) {
        let mut ride = label;
        while ride != NONE && labels.days_memo(ride) == UNKNOWN_DAYS {
            labels.set_days_memo(ride, QUEUED);
            let transfers = labels.transfers(ride);
            if self.queued_by_transfers.len() <= transfers {
                self.queued_by_transfers.resize(transfers + 1, Vec::new());
            }
            self.queued_by_transfers[transfers].push(ride);
            ride = labels.previous(ride);
        }
    }

    /// Works out the days of every queued label, within the search's horizon.
    pub fn resolve(&mut self, labels: &mut LabelArena, store: &Store, today: i32, horizon: Horizon,
                   workers: Workers) {
        if let Some(pattern_dates) = &self.pattern_dates {
            for queued in &mut self.queued_by_transfers {
                let worked_out =
                    workers.map(queued.len(), |i| label_dates(queued[i], &self.dates, labels, store, pattern_dates));
                for (label, (dates, day_shift)) in queued.drain(..).zip(worked_out) {
                    labels.set_days_memo(label, memo(self.dates.len(), day_shift));
                    self.dates.push(dates);
                }
            }
            return;
        }
        for transfers in 0..self.queued_by_transfers.len() {
            let queued = std::mem::take(&mut self.queued_by_transfers[transfers]);
            // Each part interns its own days first: few are distinct, so little is left to do on one thread
            let ranges = workers.ranges(queued.len());
            let parts = workers.map(ranges.len(), |part| {
                let mut distinct = DaysInterner::default();
                let memos: Vec<(usize, i32)> = queued[ranges[part].clone()]
                    .iter()
                    .map(|&label| {
                        let so_far = self.so_far(label, labels, store, today, horizon);
                        (distinct.intern(so_far.days), so_far.day_shift)
                    })
                    .collect();
                (distinct, memos)
            });
            for (range, (distinct, memos)) in ranges.into_iter().zip(parts) {
                let interned: Vec<usize> =
                    distinct.into_days().into_iter().map(|days| self.interned.intern(days)).collect();
                for (&label, (index, day_shift)) in queued[range].iter().zip(memos) {
                    labels.set_days_memo(label, memo(interned[index], day_shift));
                }
            }
            let mut emptied = queued;
            emptied.clear();
            self.queued_by_transfers[transfers] = emptied;
        }
    }

    /// How many days a resolved label's journey runs on; None if its first train has no calendar.
    pub fn day_count(&self, label: i32, labels: &LabelArena) -> Option<u32> {
        if self.within_four_weeks() {
            return Some(self.dates[memo_index(label, labels)].count_ones());
        }
        let days = self.days(label, labels);
        (!days.is_every_day()).then(|| days.day_count())
    }

    fn days(&self, label: i32, labels: &LabelArena) -> &ServiceDays {
        self.interned.days(memo_index(label, labels))
    }

    fn so_far(&self, label: i32, labels: &LabelArena, store: &Store, today: i32, horizon: Horizon) -> SoFar {
        let previous = labels.previous(label);
        let before = if previous == NONE {
            SoFar::start()
        } else {
            SoFar {
                days: self.days(previous, labels).clone(),
                day_shift: labels.days_memo(previous) & DAY_SHIFT_MASK,
                arrival_seconds: store.arrival_seconds(alight_event(previous, labels, store)),
                start: false,
            }
        };
        let board_event = store.first_event(labels.trip(label)) + labels.board_idx(label);
        before.with_ride(store, board_event, alight_event(label, labels, store), today, horizon)
    }
}

/// The dates from today on of the label's journey, given those of the labels before it, and its day shift.
fn label_dates(label: i32, dates: &[u64], labels: &LabelArena, store: &Store, pattern_dates: &[u64]) -> (u64, i32) {
    let board_event = store.first_event(labels.trip(label)) + labels.board_idx(label);
    let ride_dates = store.ride_dates(board_event, alight_event(label, labels, store), pattern_dates);
    let previous = labels.previous(label);
    if previous == NONE {
        return (ride_dates & HORIZON_ALL, 0);
    }
    let day_shift = day_shift_after(labels.days_memo(previous) & DAY_SHIFT_MASK,
                                    store.arrival_seconds(alight_event(previous, labels, store)),
                                    store.departure_seconds(board_event));
    (dates[memo_index(previous, labels)] & ride_dates >> day_shift, day_shift)
}

fn memo(index: usize, day_shift: i32) -> i32 {
    assert!(index <= (i32::MAX >> DAY_SHIFT_BITS) as usize, "Too many journey days");
    (index as i32) << DAY_SHIFT_BITS | day_shift
}

fn memo_index(label: i32, labels: &LabelArena) -> usize {
    (labels.days_memo(label) >> DAY_SHIFT_BITS) as usize
}

fn alight_event(label: i32, labels: &LabelArena, store: &Store) -> usize {
    store.first_event(labels.trip(label)) + labels.alight_idx(label)
}

// A journey running on fewer than this share of the most frequent candidate's days doesn't hide it
pub const MIN_DAY_SHARE_DIVISOR: u32 = 2;

/// Picks a station's journey among candidates with the same transfer count: the fastest one that runs on at least
/// half as many days as the candidate that runs most often (B26). A journey without calendar data always runs often
/// enough and sets no bar for the others. `candidates` is not empty.
/// `day_count_of` is None without calendar data.
pub fn choose_regular(candidates: &[i32], mut day_count_of: impl FnMut(i32) -> Option<u32>,
                      minutes_of: impl Fn(i32) -> i32) -> i32 {
    if candidates.len() == 1 {
        return candidates[0];
    }
    let day_counts: Vec<Option<u32>> = candidates.iter().map(|&candidate| day_count_of(candidate)).collect();
    let most_days = day_counts.iter().flatten().copied().max().unwrap_or(0);
    let mut chosen: Option<i32> = None;
    for (&candidate, day_count) in candidates.iter().zip(day_counts) {
        let runs_often_enough = day_count.is_none_or(|days| days * MIN_DAY_SHARE_DIVISOR >= most_days);
        let faster = chosen.is_none_or(|chosen| minutes_of(candidate) < minutes_of(chosen));
        if runs_often_enough && faster {
            chosen = Some(candidate);
        }
    }
    chosen.expect("a candidate with the most days runs often enough")
}

/// The candidate [`choose_regular`] picks, if that shows without the exact days: the first of the fastest, when it
/// runs on at least half of the most days a journey can. Only for journeys within `most_days`, so not for one whose
/// first train has no calendar. `days_at_least` may miss days, as the search's masks miss those of twin trips.
pub fn surely_regular(candidates: &[i32], most_days: u32, days_at_least: impl Fn(i32) -> u32,
                      minutes_of: impl Fn(i32) -> i32) -> Option<i32> {
    let fastest = candidates.iter().copied().min_by_key(|&candidate| minutes_of(candidate))?;
    (days_at_least(fastest) * MIN_DAY_SHARE_DIVISOR >= most_days).then_some(fastest)
}

/// The weekdays a journey runs on (Monday 1 to Sunday 7) and how many days: what the page words its days from.
/// None without days. A weekday counts if it runs on at least half of its dates between the first and last day.
pub fn describe(days: &ServiceDays) -> Option<(Vec<i32>, usize)> {
    let dates: Vec<i32> = days.epoch_days().collect();
    let (&first, &last) = (dates.first()?, dates.last()?);
    let mut weekdays = Vec::new();
    if dates.len() >= MIN_PATTERN_DAYS {
        let mut runs: HashMap<i32, usize> = HashMap::new();
        for &date in &dates {
            *runs.entry(crate::days::weekday(date)).or_default() += 1;
        }
        for weekday in 0..7 {
            let occurrences = (first..=last).filter(|&date| crate::days::weekday(date) == weekday).count();
            let weekday_runs = runs.get(&weekday).copied().unwrap_or(0);
            if weekday_runs > 0 && 2 * weekday_runs >= occurrences {
                weekdays.push(weekday + 1);
            }
        }
    }
    Some((weekdays, dates.len()))
}

// Below this, a weekday pattern would read as regular service
const MIN_PATTERN_DAYS: usize = 4;

#[cfg(test)]
mod tests {
    use super::*;
    use crate::search::random::Random;

    const SEED: u64 = 26;
    const STATIONS: usize = 5_000;
    const MOST_DAYS: u64 = 28;
    // Few distinct minutes make equally fast candidates common
    const DISTINCT_MINUTES: u64 = 4;

    #[test]
    fn a_surely_regular_candidate_is_the_one_all_exact_days_choose() {
        let mut random = Random(SEED);
        let mut sure = 0;
        for station in 0..STATIONS {
            let candidates: Vec<i32> = (0..2 + random.below(4) as i32).collect();
            let minutes: Vec<i32> = candidates.iter().map(|_| random.below(DISTINCT_MINUTES) as i32).collect();
            let days: Vec<u32> = candidates.iter().map(|_| random.below(MOST_DAYS + 1) as u32).collect();
            let known_days: Vec<u32> = days.iter().map(|&days| random.below(u64::from(days) + 1) as u32).collect();
            let minutes_of = |candidate: i32| minutes[candidate as usize];
            let chosen = choose_regular(&candidates, |candidate| Some(days[candidate as usize]), minutes_of);
            let surely = surely_regular(&candidates, MOST_DAYS as u32, |candidate| known_days[candidate as usize],
                                        minutes_of);
            if let Some(surely) = surely {
                assert_eq!(surely, chosen, "Station {station}");
                sure += 1;
            }
        }
        assert!(sure > STATIONS / 10, "Only {sure} sure choices");
    }
}
