//! Per stop of every trip a search reaches: the shortest duration there, the days of that ride, and the days of
//! every ride recorded there (Java's `TripProgressFlat`). A ride stops where it is no faster on all its days. Trips
//! get slots when the search first reaches them, marked with the search's generation.

use crate::store::Store;

const UNREACHED: u16 = u16::MAX;

pub struct TripProgress {
    // Per trip: the slot of its first event minus that event, valid while the trip carries this search's generation
    trip_base: Vec<isize>,
    trip_generation: Vec<u32>,
    generation: u32,
    duration_minutes: Vec<u16>,
    fastest_days: Vec<u64>,
    reached_days: Vec<u64>,
}

impl TripProgress {
    pub fn new(store: &Store) -> Self {
        TripProgress {
            trip_base: vec![0; store.trip_count()],
            trip_generation: vec![0; store.trip_count()],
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
            self.trip_generation.fill(0);
            self.generation = 1;
        }
    }

    /// Marks the trip reached if this search has not reached it yet: true if it did, and its slots must be placed.
    pub fn claim(&mut self, trip: usize) -> bool {
        if self.reached(trip) {
            return false;
        }
        self.trip_generation[trip] = self.generation;
        true
    }

    /// Gives a claimed trip's events unreached slots after the last ones.
    pub fn place(&mut self, trip: usize, first_event: usize, end_event: usize) {
        let first_slot = self.duration_minutes.len();
        self.trip_base[trip] = first_slot as isize - first_event as isize;
        let end_slot = first_slot + end_event - first_event;
        self.duration_minutes.resize(end_slot, UNREACHED);
        self.fastest_days.resize(end_slot, 0);
        self.reached_days.resize(end_slot, 0);
    }

    pub fn reached(&self, trip: usize) -> bool {
        self.trip_generation[trip] == self.generation
    }

    /// The slot of an event of a trip this search reached.
    pub fn slot(&self, trip: usize, event: usize) -> usize {
        (self.trip_base[trip] + event as isize) as usize
    }

    /// The shortest duration recorded in the slot; above every journey's minutes if none.
    pub fn duration_at(&self, slot: usize) -> i32 {
        i32::from(self.duration_minutes[slot])
    }

    pub fn reached_days_at(&self, slot: usize) -> u64 {
        self.reached_days[slot]
    }

    pub fn reached_no_slower(&self, slot: usize, minutes: i32, days: u64) -> bool {
        i32::from(self.duration_minutes[slot]) <= minutes && days & !self.reached_days[slot] == 0
    }

    pub fn reached_faster(&self, slot: usize, minutes: i32, days: u64) -> bool {
        i32::from(self.duration_minutes[slot]) < minutes && days & !self.fastest_days[slot] == 0
    }

    pub fn record(&mut self, slot: usize, minutes: i32, days: u64) {
        self.reached_days[slot] |= days;
        if minutes >= i32::from(self.duration_minutes[slot]) {
            return;
        }
        self.duration_minutes[slot] = minutes as u16;
        self.fastest_days[slot] = days;
    }
}
