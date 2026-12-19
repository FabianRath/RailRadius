//! The labels of one search as parallel columns: the arrivals that become candidates or are boarded from, each with its
//! trip, where it boarded and left, its duration, its journey's day mask and the label before its transfer. Trims drop
//! the labels no later round reads; kept labels stay in order.

use crate::store::{Store, packed_minutes};

pub const NONE: i32 = -1;
pub const UNKNOWN_DAYS: i32 = -1;

#[derive(Default)]
pub struct LabelArena {
    trip: Vec<i32>,
    previous: Vec<i32>,
    duration_minutes: Vec<u16>,
    board_idx: Vec<i16>,
    alight_idx: Vec<i16>,
    horizon_days: Vec<u64>,
    days_memo: Vec<i32>,
    // A trim's bitset of kept labels, and per word of it how many labels the words before keep
    kept: Vec<u64>,
    kept_before: Vec<i32>,
}

/// The label columns a result keeps.
pub struct ResultLabels {
    pub trip: Vec<i32>,
    pub previous: Vec<i32>,
    pub duration_minutes: Vec<u16>,
    pub board_idx: Vec<i16>,
    pub alight_idx: Vec<i16>,
    pub transfers: Vec<u8>,
}

impl LabelArena {
    pub fn clear(&mut self) {
        self.trip.clear();
        self.previous.clear();
        self.duration_minutes.clear();
        self.board_idx.clear();
        self.alight_idx.clear();
        self.horizon_days.clear();
        self.days_memo.clear();
    }

    pub fn len(&self) -> usize {
        self.trip.len()
    }

    /// `previous` is the label boarded from, [`NONE`] for a first ride; `days` its mask.
    pub fn add(&mut self, trip: usize, board: usize, alight: usize, minutes: i32, previous: i32, days: u64) -> i32 {
        let label = self.reserve(1);
        self.set(label, trip, board, alight, minutes, previous, days);
        label as i32
    }

    /// Makes room for count labels after the last one, to [`Self::set`] later. Returns the first of them.
    pub fn reserve(&mut self, count: usize) -> usize {
        let first = self.len();
        let size = first + count;
        self.trip.resize(size, 0);
        self.previous.resize(size, NONE);
        self.duration_minutes.resize(size, 0);
        self.board_idx.resize(size, 0);
        self.alight_idx.resize(size, 0);
        self.horizon_days.resize(size, 0);
        self.days_memo.resize(size, UNKNOWN_DAYS);
        first
    }

    #[allow(clippy::too_many_arguments)]
    pub fn set(&mut self, label: usize, trip: usize, board: usize, alight: usize, minutes: i32, previous: i32,
               days: u64) {
        let alight_idx = i16::try_from(alight).unwrap_or_else(|_| panic!("Trip {trip} has too many stops"));
        self.trip[label] = trip as i32;
        self.previous[label] = previous;
        self.duration_minutes[label] = packed_minutes(minutes).unwrap_or_else(|message| panic!("{message}"));
        self.board_idx[label] = board as i16;
        self.alight_idx[label] = alight_idx;
        self.horizon_days[label] = days;
        self.days_memo[label] = UNKNOWN_DAYS;
    }

    pub fn trip(&self, label: i32) -> usize {
        self.trip[label as usize] as usize
    }

    pub fn previous(&self, label: i32) -> i32 {
        self.previous[label as usize]
    }

    pub fn duration_minutes(&self, label: i32) -> i32 {
        i32::from(self.duration_minutes[label as usize])
    }

    pub fn board_idx(&self, label: i32) -> usize {
        self.board_idx[label as usize] as usize
    }

    pub fn alight_idx(&self, label: i32) -> usize {
        self.alight_idx[label as usize] as usize
    }

    /// One per ride before the label's.
    pub fn transfers(&self, label: i32) -> usize {
        let mut count = 0;
        let mut ride = self.previous(label);
        while ride != NONE {
            count += 1;
            ride = self.previous(ride);
        }
        count
    }

    /// Whether the label's ride or one before it is on a trip whose days are estimated (#259).
    pub fn rides_estimated_trip(&self, label: i32, store: &Store) -> bool {
        rides_estimated_trip(label, &self.trip, &self.previous, store)
    }

    pub fn horizon_days(&self, label: i32) -> u64 {
        self.horizon_days[label as usize]
    }

    pub fn days_memo(&self, label: i32) -> i32 {
        self.days_memo[label as usize]
    }

    pub fn set_days_memo(&mut self, label: i32, memo: i32) {
        self.days_memo[label as usize] = memo;
    }

    /// Starts marking the labels the next [`Self::trim`] keeps: none so far.
    pub fn start_trim(&mut self) {
        let words = self.len().div_ceil(64);
        self.kept.clear();
        self.kept.resize(words, 0);
        self.kept_before.resize(words, 0);
    }

    /// Marks the label and every ride before its transfers for the next trim.
    pub fn keep_with_earlier_rides(&mut self, label: i32) {
        let mut ride = label;
        while ride != NONE && self.kept[ride as usize / 64] & 1 << (ride % 64) == 0 {
            self.kept[ride as usize / 64] |= 1 << (ride % 64);
            ride = self.previous(ride);
        }
    }

    /// Drops every label not marked since [`Self::start_trim`]. Until the next trim, [`Self::trimmed_index`] maps a
    /// kept label's old index to its new one.
    pub fn trim(&mut self) {
        let words = self.len().div_ceil(64);
        let mut kept_count = 0;
        for word in 0..words {
            self.kept_before[word] = kept_count;
            kept_count += self.kept[word].count_ones() as i32;
        }
        // Each kept label moves down or stays, so it never overwrites one that has yet to move
        for word in 0..words {
            let mut bits = self.kept[word];
            while bits != 0 {
                self.move_to((word * 64) as i32 | bits.trailing_zeros() as i32);
                bits &= bits - 1;
            }
        }
        let size = kept_count as usize;
        self.trip.truncate(size);
        self.previous.truncate(size);
        self.duration_minutes.truncate(size);
        self.board_idx.truncate(size);
        self.alight_idx.truncate(size);
        self.horizon_days.truncate(size);
        self.days_memo.truncate(size);
    }

    /// The new index of a label kept by the last trim.
    pub fn trimmed_index(&self, label: i32) -> i32 {
        let word = label as usize / 64;
        self.kept_before[word] + (self.kept[word] & ((1u64 << (label % 64)) - 1)).count_ones() as i32
    }

    pub fn result_labels(&self) -> ResultLabels {
        // A label comes after the one it boarded from
        let mut transfers = vec![0u8; self.len()];
        for label in 0..self.len() {
            let previous = self.previous[label];
            if previous != NONE {
                transfers[label] = transfers[previous as usize] + 1;
            }
        }
        ResultLabels {
            trip: self.trip.clone(),
            previous: self.previous.clone(),
            duration_minutes: self.duration_minutes.clone(),
            board_idx: self.board_idx.clone(),
            alight_idx: self.alight_idx.clone(),
            transfers,
        }
    }

    fn move_to(&mut self, label: i32) {
        let to = self.trimmed_index(label) as usize;
        let from = label as usize;
        self.trip[to] = self.trip[from];
        let previous = self.previous[from];
        self.previous[to] = if previous == NONE { NONE } else { self.trimmed_index(previous) };
        self.duration_minutes[to] = self.duration_minutes[from];
        self.board_idx[to] = self.board_idx[from];
        self.alight_idx[to] = self.alight_idx[from];
        self.horizon_days[to] = self.horizon_days[from];
        self.days_memo[to] = self.days_memo[from];
    }
}

/// Whether a ride of a label's journey is on a trip with estimated days, on any label columns.
pub fn rides_estimated_trip(label: i32, trip: &[i32], previous: &[i32], store: &Store) -> bool {
    let mut ride = label;
    while ride != NONE {
        if store.is_estimated(trip[ride as usize] as usize) {
            return true;
        }
        ride = previous[ride as usize];
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_label_returns_the_minutes_it_was_given() {
        let mut labels = LabelArena::default();
        let label = labels.add(0, 0, 1, 40_000, NONE, u64::MAX);

        assert_eq!(labels.duration_minutes(label), 40_000);
        assert_eq!(labels.result_labels().duration_minutes, [40_000]);
    }
}
