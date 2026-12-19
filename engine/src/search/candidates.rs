//! The candidate rides of every station's result (Java's `StationCandidatesFlat`): per station the fastest ride of
//! the newest transfer count and those at most [`MAX_SLOWER_MINUTES`] slower, all faster than every ride with fewer
//! transfers, in the order they were offered.

use super::arena::LabelArena;

/// A journey this much slower than the fastest can still be shown for a station, if it runs more often.
pub const MAX_SLOWER_MINUTES: i32 = 30;
const NEVER_REACHED: i32 = -1;
pub const NONE: i32 = -1;

pub struct StationCandidates {
    transfers: Vec<i32>,
    fastest_with_fewer_minutes: Vec<i32>,
    fastest_minutes: Vec<i32>,
    head: Vec<i32>,
    tail: Vec<i32>,
    // Per slot: its candidate's label, and the next slot of the station's list
    slot_labels: Vec<i32>,
    slot_next: Vec<i32>,
}

impl StationCandidates {
    pub fn new(station_count: usize) -> Self {
        StationCandidates {
            transfers: vec![NEVER_REACHED; station_count],
            fastest_with_fewer_minutes: vec![i32::MAX; station_count],
            fastest_minutes: vec![i32::MAX; station_count],
            head: vec![NONE; station_count],
            tail: vec![NONE; station_count],
            slot_labels: Vec::new(),
            slot_next: Vec::new(),
        }
    }

    pub fn clear(&mut self) {
        self.transfers.fill(NEVER_REACHED);
        self.fastest_with_fewer_minutes.fill(i32::MAX);
        self.fastest_minutes.fill(i32::MAX);
        self.end_round();
    }

    /// After the round's paths are chosen: no later round reads its candidates.
    pub fn end_round(&mut self) {
        self.slot_labels.clear();
        self.slot_next.clear();
    }

    /// Before offering a ride with this many transfers: true if it is the station's first one, so the station joins
    /// the round's stations.
    pub fn enter(&mut self, station: usize, ride_transfers: i32) -> bool {
        if self.transfers[station] == ride_transfers {
            return false;
        }
        self.fastest_with_fewer_minutes[station] =
            self.fastest_with_fewer_minutes[station].min(self.fastest_minutes[station]);
        self.fastest_minutes[station] = i32::MAX;
        self.transfers[station] = ride_transfers;
        self.head[station] = NONE;
        self.tail[station] = NONE;
        true
    }

    /// Before a round: a ride this long or longer becomes no candidate of the station in it or any later round.
    pub fn fastest_before(&self, station: usize) -> i32 {
        self.fastest_with_fewer_minutes[station].min(self.fastest_minutes[station])
    }

    pub fn accepts(&self, station: usize, minutes: i32) -> bool {
        minutes < self.fastest_with_fewer_minutes[station]
            && minutes - MAX_SLOWER_MINUTES <= self.fastest_minutes[station]
    }

    /// Adds an accepted ride, dropping the candidates it makes too slow.
    pub fn add(&mut self, station: usize, label: i32, labels: &LabelArena) {
        let minutes = labels.duration_minutes(label);
        if minutes < self.fastest_minutes[station] {
            self.fastest_minutes[station] = minutes;
            self.remove_slower_than(station, minutes + MAX_SLOWER_MINUTES, labels);
        }
        self.append(station, label);
    }

    /// The station's candidate labels of its newest transfer count, in order.
    pub fn labels(&self, station: usize) -> Vec<i32> {
        let mut labels = Vec::new();
        let mut slot = self.head[station];
        while slot != NONE {
            labels.push(self.slot_labels[slot as usize]);
            slot = self.slot_next[slot as usize];
        }
        labels
    }

    fn append(&mut self, station: usize, label: i32) {
        let slot = self.slot_labels.len() as i32;
        self.slot_labels.push(label);
        self.slot_next.push(NONE);
        if self.tail[station] == NONE {
            self.head[station] = slot;
        } else {
            self.slot_next[self.tail[station] as usize] = slot;
        }
        self.tail[station] = slot;
    }

    fn remove_slower_than(&mut self, station: usize, max_minutes: i32, labels: &LabelArena) {
        let mut kept = NONE;
        let mut slot = self.head[station];
        while slot != NONE {
            let next = self.slot_next[slot as usize];
            if labels.duration_minutes(self.slot_labels[slot as usize]) <= max_minutes {
                if kept == NONE {
                    self.head[station] = slot;
                } else {
                    self.slot_next[kept as usize] = slot;
                }
                kept = slot;
            }
            slot = next;
        }
        if kept == NONE {
            self.head[station] = NONE;
        } else {
            self.slot_next[kept as usize] = NONE;
        }
        self.tail[station] = kept;
    }
}
