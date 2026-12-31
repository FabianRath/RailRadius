//! What a search within a journey limit may leave out. A station's path there is the one with the fewest changes among
//! the journeys within the limit, so an arrival counts also where a slower one with fewer changes was before it: no day
//! is settled. What bounds the search are the minutes a journey may have taken to still get to a station without a
//! path. Rides count with the shortest legs of their stop sequence, waits with the shortest wait, so nothing needed is
//! left out.

use super::starts::Starts;
use super::timetable::{NOT_LEFT, Timetable};

// Leads nowhere, however short the journey was
const NEVER: i16 = -1;
// Far above every journey, and below i16's end with a day's minutes added
const LONGEST_LIMIT: i32 = 30_000;
// After fewer rides in the last round, a round takes less time than working out its bounds
const MANY_RIDES: usize = if cfg!(test) { 3 } else { 2_000 };

#[derive(Default)]
pub struct Bounds {
    limit: i32,
    min_wait_minutes: i32,
    max_transfers: usize,
    starts: Vec<usize>,
    // Worked out, as a round before had many rides; until then only the limit counts
    active: bool,
    // The stop sequences a journey within the limit can get to, by where they start and end
    sequences: Vec<(u32, u32)>,
    // Per station the most minutes with which an arrival gives it a path: the limit, NEVER once it has one
    path: Vec<i16>,
    // Per station the most minutes with which an arrival helps, and with which it boards something that does
    arrive: Vec<i16>,
    feed: Vec<i16>,
    // Per stop of the sequences the most minutes with which boarding there helps
    board: Vec<i16>,
}

impl Bounds {
    /// For a search from the starts whose journeys take at most these minutes.
    pub fn start(&mut self, table: &Timetable, starts: &Starts, min_wait_minutes: i32, limit: i32,
                 max_transfers: usize) {
        self.starts = starts.stations().collect();
        (self.min_wait_minutes, self.max_transfers) = (min_wait_minutes, max_transfers);
        self.limit = limit.min(LONGEST_LIMIT);
        self.active = false;
        self.path.clear();
        self.path.resize(table.station_count, self.limit as i16);
        starts.stations().for_each(|start| self.path[start] = NEVER);
    }

    pub fn is_open(&self, station: usize) -> bool {
        self.path[station] != NEVER
    }

    /// The station has its path.
    pub fn close(&mut self, station: usize) {
        self.path[station] = NEVER;
    }

    /// The most minutes with which boarding at the stop of the sequences helps; negative if none do.
    #[inline(always)]
    pub fn board_minutes(&self, sequence_stop: usize) -> i32 {
        if self.active { i32::from(self.board[sequence_stop]) } else { self.limit }
    }

    /// The most minutes with which arriving at the station boards something that helps; negative if none do.
    pub fn feed_minutes(&self, station: usize) -> i32 {
        if self.active { i32::from(self.feed[station]) } else { self.limit }
    }

    /// Works out the bounds of a round, back from the last one.
    pub fn prepare_round(&mut self, table: &Timetable, round: usize, last_rides: usize) {
        if !self.active {
            if last_rides < MANY_RIDES {
                return;
            }
            self.activate(table);
        }
        self.arrive.clone_from(&self.path);
        self.feed.resize(table.station_count, NEVER);
        for rides_after in (0..=self.max_transfers - round).rev() {
            self.go_back_a_ride(table);
            self.starts.iter().for_each(|&start| self.feed[start] = NEVER);
            if rides_after > 0 {
                let mut changed = false;
                for ((arrive, &feed), &path) in self.arrive.iter_mut().zip(&self.feed).zip(&self.path) {
                    let next = feed.max(path);
                    changed |= next != *arrive;
                    *arrive = next;
                }
                // Every further ride back would find the same
                if !changed {
                    break;
                }
            }
        }
    }

    /// Leaves out what no journey within the limit can get to.
    fn activate(&mut self, table: &Timetable) {
        self.active = true;
        self.board.clear();
        self.board.resize(table.sequence_station.len(), NEVER);
        self.sequences.clear();
        let all = table.sequence_start.windows(2).map(|sequence| (sequence[0], sequence[1]));
        let shortest = self.shortest_journeys(table);
        let within = |station: usize| i32::from(shortest[station]) <= self.limit;
        for (station, path) in self.path.iter_mut().enumerate() {
            if !within(station) {
                *path = NEVER;
            }
        }
        self.sequences.extend(all.filter(|&(from, to)| {
            let stations = &table.sequence_station[from as usize..to as usize];
            stations.iter().any(|&station| within((station & !NOT_LEFT) as usize))
        }));
    }

    /// Per station the fewest minutes any journey could take there.
    fn shortest_journeys(&self, table: &Timetable) -> Vec<i16> {
        let mut shortest = vec![i16::MAX; table.station_count];
        let mut before = shortest.clone();
        for round in 0..=self.max_transfers {
            let wait = if round == 0 {
                self.starts.iter().for_each(|&start| before[start] = 0);
                0
            } else {
                before.clone_from(&shortest);
                self.starts.iter().for_each(|&start| before[start] = i16::MAX);
                self.min_wait_minutes
            };
            for sequence in table.sequence_start.windows(2) {
                let stops = sequence[0] as usize..sequence[1] as usize;
                let mut least = i32::from(i16::MAX);
                for (&station, &(arrival, departure)) in
                    table.sequence_station[stops.clone()].iter().zip(&table.sequence_minutes[stops])
                {
                    let index = (station & !NOT_LEFT) as usize;
                    let minutes = least + i32::from(arrival);
                    if station & NOT_LEFT == 0 && minutes < i32::from(shortest[index]) {
                        shortest[index] = minutes as i16;
                    }
                    if before[index] != i16::MAX {
                        least = least.min(i32::from(before[index]) + wait - i32::from(departure));
                    }
                }
            }
        }
        shortest
    }

    /// From with how many minutes arriving helps to with how many boarding does.
    fn go_back_a_ride(&mut self, table: &Timetable) {
        self.feed.fill(NEVER);
        for &(from, to) in &self.sequences {
            let mut most = i32::MIN / 2;
            for at in (from as usize..to as usize).rev() {
                let station = table.sequence_station[at];
                let (arrival, departure) = table.sequence_minutes[at];
                let index = (station & !NOT_LEFT) as usize;
                let board = (most + i32::from(departure)).max(i32::from(NEVER));
                self.board[at] = board as i16;
                let feed = (board - self.min_wait_minutes).max(i32::from(NEVER)) as i16;
                self.feed[index] = self.feed[index].max(feed);
                let arrive = self.arrive[index];
                if station & NOT_LEFT == 0 && arrive != NEVER {
                    most = most.max(i32::from(arrive) - i32::from(arrival));
                }
            }
        }
    }
}
