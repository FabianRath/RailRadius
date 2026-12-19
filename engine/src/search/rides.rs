//! The rides of one round, a row per boarded trip, kept until the next round has boarded from their arrivals. Ride r
//! has records `record_start(r)` up to `record_start(r + 1)`, one per stop after its board event that it recorded.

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

#[cfg(test)]
mod tests {
    use super::*;

    const EVERY_DAY: u64 = u64::MAX;

    // A search that goes on after its result (#187) trims the arena while the last round's rides wait to be boarded
    // from: they must keep their labels and point to them where the trim moved them
    #[test]
    fn rides_keep_the_labels_they_boarded_from_through_a_trim() {
        let mut labels = LabelArena::default();
        labels.add(0, 0, 1, 10, NONE, EVERY_DAY);
        let first = labels.add(1, 0, 1, 20, NONE, EVERY_DAY);
        labels.add(2, 0, 1, 30, NONE, EVERY_DAY);
        let second = labels.add(3, 1, 2, 40, first, EVERY_DAY);
        let mut rides = RoundRides::default();
        rides.add(0, second, 40, EVERY_DAY, 1);
        rides.add(5, NONE, 0, EVERY_DAY, 1);

        labels.start_trim();
        rides.keep_boarded_from(&mut labels);
        labels.trim();
        rides.remap_boarded_from(&labels);

        assert_eq!(labels.len(), 2);
        assert_eq!(labels.trip(rides.previous(0)), 3);
        assert_eq!(labels.trip(labels.previous(rides.previous(0))), 1);
        assert_eq!(rides.previous(1), NONE);
    }
}
