//! The exact days on which a journey runs (as the server's `JourneyRunningDays` works them out for a result). The
//! search keeps a journey's days as bits of its horizon; the dates are worked out here, twin trips' days added, for
//! the journeys a station chooses among and for the journeys shown.

use std::collections::HashMap;

use super::arena::{LabelArena, NONE, UNKNOWN_DAYS};
use super::parallel::Workers;
use crate::days::{DaysInterner, Horizon, ServiceDays};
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
        let day_shift = if store.departure_seconds(board_event) < self.arrival_seconds {
            self.day_shift + 1
        } else {
            self.day_shift
        };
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

const QUEUED: i32 = -2;
// A memo is the interned days' index << DAY_SHIFT_BITS | the day shift
const DAY_SHIFT_BITS: u32 = 7;
const DAY_SHIFT_MASK: i32 = (1 << DAY_SHIFT_BITS) - 1;

/// Per label the days of its journey, worked out once and interned per search. Candidates ask first
/// ([`Self::request`]), which also queues every earlier ride of theirs with unknown days; [`Self::resolve`] works them
/// out by ascending transfers.
#[derive(Default)]
pub struct LabelDays {
    queued_by_transfers: Vec<Vec<i32>>,
    interned: DaysInterner,
}

impl LabelDays {
    pub fn clear(&mut self) {
        self.interned = DaysInterner::default();
        self.queued_by_transfers.iter_mut().for_each(Vec::clear);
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
                    let index = interned[index] as i32;
                    assert!(index <= i32::MAX >> DAY_SHIFT_BITS, "Too many distinct journey days");
                    labels.set_days_memo(label, index << DAY_SHIFT_BITS | day_shift);
                }
            }
            let mut emptied = queued;
            emptied.clear();
            self.queued_by_transfers[transfers] = emptied;
        }
    }

    /// The days of a resolved label's journey.
    pub fn days(&self, label: i32, labels: &LabelArena) -> &ServiceDays {
        self.interned.days((labels.days_memo(label) >> DAY_SHIFT_BITS) as usize)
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

fn alight_event(label: i32, labels: &LabelArena, store: &Store) -> usize {
    store.first_event(labels.trip(label)) + labels.alight_idx(label)
}

// A journey running on fewer than this share of the most frequent candidate's days doesn't hide it
const MIN_DAY_SHARE_DIVISOR: u32 = 2;

/// Picks a station's journey among candidates with the same transfer count: the fastest one that runs on at least
/// half as many days as the candidate that runs most often (B26). A journey without calendar data always runs often
/// enough and sets no bar for the others. `candidates` is not empty.
pub fn choose_regular(candidates: &[i32], days_of: impl Fn(i32) -> ServiceDays, minutes_of: impl Fn(i32) -> i32)
                      -> i32 {
    if candidates.len() == 1 {
        return candidates[0];
    }
    let days: Vec<ServiceDays> = candidates.iter().map(|&candidate| days_of(candidate)).collect();
    let most_days = days.iter().filter(|days| !days.is_every_day()).map(ServiceDays::day_count).max().unwrap_or(0);
    let mut chosen: Option<i32> = None;
    for (&candidate, candidate_days) in candidates.iter().zip(&days) {
        let runs_often_enough =
            candidate_days.is_every_day() || candidate_days.day_count() * MIN_DAY_SHARE_DIVISOR >= most_days;
        let faster = chosen.is_none_or(|chosen| minutes_of(candidate) < minutes_of(chosen));
        if runs_often_enough && faster {
            chosen = Some(candidate);
        }
    }
    chosen.expect("a candidate with the most days runs often enough")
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
