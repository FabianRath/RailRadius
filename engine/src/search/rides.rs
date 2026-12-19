//! The rides of one round, a row per boarded trip, kept until the next round has boarded from their arrivals (Java's
//! `RoundRides`). Ride r has records `record_start(r)` up to `record_start(r + 1)`, one per stop after its board
//! event that it recorded.

use super::arena::{LabelArena, NONE};

#[derive(Default)]
pub struct RoundRides {
    board_event: Vec<usize>,
    previous: Vec<i32>,
    board_minutes: Vec<i32>,
    days: Vec<u64>,
    // Records of the rides up to r, inclusive
    record_end: Vec<usize>,
}

impl RoundRides {
    pub fn clear(&mut self) {
        self.board_event.clear();
        self.previous.clear();
        self.board_minutes.clear();
        self.days.clear();
        self.record_end.clear();
    }

    pub fn len(&self) -> usize {
        self.board_event.len()
    }

    pub fn add(&mut self, board_event: usize, previous: i32, board_minutes: i32, days: u64, recorded_stops: usize) {
        let end = self.record_count() + recorded_stops;
        self.board_event.push(board_event);
        self.previous.push(previous);
        self.board_minutes.push(board_minutes);
        self.days.push(days);
        self.record_end.push(end);
    }

    pub fn board_event(&self, ride: usize) -> usize {
        self.board_event[ride]
    }

    pub fn previous(&self, ride: usize) -> i32 {
        self.previous[ride]
    }

    /// The journey's minutes when the ride leaves its board event.
    pub fn board_minutes(&self, ride: usize) -> i32 {
        self.board_minutes[ride]
    }

    pub fn days(&self, ride: usize) -> u64 {
        self.days[ride]
    }

    pub fn record_start(&self, ride: usize) -> usize {
        if ride == 0 { 0 } else { self.record_end[ride - 1] }
    }

    pub fn record_count(&self) -> usize {
        self.record_end.last().copied().unwrap_or(0)
    }

    /// Marks the label each ride boarded from, with the rides before it, for the arena's next trim.
    pub fn keep_boarded_from(&self, labels: &mut LabelArena) {
        for &previous in &self.previous {
            if previous != NONE {
                labels.keep_with_earlier_rides(previous);
            }
        }
    }

    /// After that trim: the labels boarded from by their new indexes.
    pub fn remap_boarded_from(&mut self, labels: &LabelArena) {
        for previous in &mut self.previous {
            if *previous != NONE {
                *previous = labels.trimmed_index(*previous);
            }
        }
    }
}
