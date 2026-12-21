//! Per stop of every trip a search reaches: the shortest duration there, the days of that ride, and the days of every
//! ride recorded there. A ride stops where it is no faster on all its days. Trips get slots when the search first
//! reaches them, marked with the search's generation.
//!
//! Threads share it, but each trip is claimed, placed and recorded by one thread at a time: the atomics only let them
//! write to their own trips' values at once.

use std::sync::atomic::{AtomicIsize, AtomicU16, AtomicU32, AtomicU64, Ordering::Relaxed};

use crate::store::Store;

const UNREACHED: u16 = u16::MAX;

pub struct TripProgress {
    // Per trip: the slot of its first event minus that event, valid while the trip carries this search's generation
    trip_base: Vec<AtomicIsize>,
    trip_generation: Vec<AtomicU32>,
    generation: u32,
    duration_minutes: Vec<AtomicU16>,
    fastest_days: Vec<AtomicU64>,
    reached_days: Vec<AtomicU64>,
}

impl TripProgress {
    pub fn new(store: &Store) -> Self {
        TripProgress {
            trip_base: (0..store.trip_count()).map(|_| AtomicIsize::new(0)).collect(),
            trip_generation: (0..store.trip_count()).map(|_| AtomicU32::new(0)).collect(),
            generation: 0,
            duration_minutes: Vec::new(),
            fastest_days: Vec::new(),
            reached_days: Vec::new(),
        }
    }

    pub fn start_search(&mut self) {
        self.duration_minutes.clear();
        self.fastest_days.clear();
        self.reached_days.clear();
        self.generation = self.generation.wrapping_add(1);
        // After 2^32 searches a stamp could match again
        if self.generation == 0 {
            self.trip_generation.iter_mut().for_each(|generation| *generation.get_mut() = 0);
            self.generation = 1;
        }
    }

    /// Marks the trip reached if this search has not reached it yet: true if it did, and its slots must be placed.
    pub fn claim(&self, trip: usize) -> bool {
        if self.reached(trip) {
            return false;
        }
        self.trip_generation[trip].store(self.generation, Relaxed);
        true
    }

    /// Adds unreached slots after the last ones, for claimed trips to be placed in. Returns the first of them.
    pub fn allocate(&mut self, slots: usize) -> usize {
        let first_slot = self.duration_minutes.len();
        let end_slot = first_slot + slots;
        self.duration_minutes.resize_with(end_slot, || AtomicU16::new(UNREACHED));
        self.fastest_days.resize_with(end_slot, AtomicU64::default);
        self.reached_days.resize_with(end_slot, AtomicU64::default);
        first_slot
    }

    /// Gives a claimed trip's events the slots from `first_slot` on.
    pub fn place(&self, trip: usize, first_event: usize, first_slot: usize) {
        self.trip_base[trip].store(first_slot as isize - first_event as isize, Relaxed);
    }

    pub fn reached(&self, trip: usize) -> bool {
        self.trip_generation[trip].load(Relaxed) == self.generation
    }

    /// The slot of an event of a trip this search reached.
    pub fn slot(&self, trip: usize, event: usize) -> usize {
        (self.trip_base[trip].load(Relaxed) + event as isize) as usize
    }

    /// The shortest duration recorded in the slot; above every journey's minutes if none.
    pub fn duration_at(&self, slot: usize) -> i32 {
        i32::from(self.duration_minutes[slot].load(Relaxed))
    }

    pub fn reached_days_at(&self, slot: usize) -> u64 {
        self.reached_days[slot].load(Relaxed)
    }

    pub fn reached_no_slower(&self, slot: usize, minutes: i32, days: u64) -> bool {
        self.duration_at(slot) <= minutes && days & !self.reached_days_at(slot) == 0
    }

    pub fn reached_faster(&self, slot: usize, minutes: i32, days: u64) -> bool {
        self.duration_at(slot) < minutes && days & !self.fastest_days[slot].load(Relaxed) == 0
    }

    pub fn record(&self, slot: usize, minutes: i32, days: u64) {
        self.reached_days[slot].store(self.reached_days_at(slot) | days, Relaxed);
        if minutes >= self.duration_at(slot) {
            return;
        }
        self.duration_minutes[slot].store(minutes as u16, Relaxed);
        self.fastest_days[slot].store(days, Relaxed);
    }
}
