//! The riding step of a round: the trips take what the stations caught, and settle what the round reached.

use std::sync::atomic::{AtomicU8, Ordering::Relaxed};

use super::trip_days::DaysPart;
use super::{Catch, FEW_TRIPS, Reach};
use crate::search::common::{PART_TRIPS, PART_WORDS, bits_of, make_room, set, unset};
use crate::search::lists::{stop_of, trip_of};
use crate::search::pool::{Pool, into_lanes, sort_into_lanes};
use crate::search::starts::Starts;
use crate::search::timetable::{NOT_LEFT, Timetable};

/// Days a trip was first reached on in a round, over the stops from `from` up to before `to`.
// Packed like [`Catch`]: 12 bytes instead of 16
#[derive(Clone, Copy)]
#[repr(C, packed(4))]
pub(super) struct Piece {
    pub(super) days: u64,
    pub(super) from: u8,
    pub(super) to: u8,
    pub(super) last_of_trip: bool,
}

pub(super) const NO_PIECE: Piece = Piece { days: 0, from: 0, to: 0, last_of_trip: true };

/// A trip that a round reached: its pieces, and the last stop at a station the round found (0 if none).
#[derive(Clone, Copy)]
pub(super) struct Row {
    pub(super) first_piece: u32,
    // In its part
    pub(super) trip: u16,
    pub(super) target: u8,
}

/// A cut's catches by the lane of their trip, in order: place and days, and where each lane's start, one more for the
/// end.
#[derive(Default)]
pub(super) struct ByLane {
    rides: Vec<(u32, u64)>,
    start: Vec<usize>,
}

/// What the rounds reached of the trips of one part, by round and trip.
#[derive(Default)]
pub(super) struct Part {
    pub(super) pieces: Vec<Piece>,
    pub(super) rows: Vec<Row>,
    // Where each round's rows start
    pub(super) row_start: Vec<usize>,
}

impl Part {
    pub(super) fn rows_of_last(&self) -> &[Row] {
        &self.rows[self.row_start.last().copied().unwrap_or(0)..]
    }

    /// The pieces the round gave a trip of the part, and those after them.
    pub(super) fn pieces_of(&self, round: usize, trip: usize) -> &[Piece] {
        let rows = self.rows_of(round);
        let row = rows.binary_search_by_key(&trip, |row| usize::from(row.trip)).expect("a trip of the round");
        &self.pieces[rows[row].first_piece as usize..]
    }

    pub(super) fn rows_of(&self, round: usize) -> &[Row] {
        let end = self.row_start.get(round + 1).copied().unwrap_or(self.rows.len());
        &self.rows[self.row_start[round]..end]
    }
}

impl Reach {
    /// The trips take what the stations caught, in order, then settle what the round reached and list it by trip.
    pub(super) fn ride_and_settle(
        &mut self, table: &Timetable, pool: &mut Pool, starts: &Starts, round: usize, count: usize,
    ) {
        let cuts = &self.cuts[self.round_cuts[round]..self.round_cuts[round + 1]];
        let by_lane = &self.by_lane;
        let caught: usize = cuts.iter().map(|cut| cut.catches.len()).sum();
        let found_in = &self.found_in;
        let parts = self.days.parts().zip(&mut self.parts).zip(self.last.first.chunks_mut(PART_TRIPS))
            .zip(self.last.has.chunks_mut(PART_WORDS)).zip(self.touched.chunks_mut(PART_WORDS)).enumerate()
            .map(|(part, ((((days, reached), last_first), last_has), touched))| {
                PartRound { first_trip: part * PART_TRIPS, days, reached, last_first, last_has, touched }
            });
        self.arrived.iter_mut().for_each(|arrived| arrived.fill(0));
        let lanes = into_lanes(count, parts).into_iter().zip(&mut self.arrived).enumerate();
        pool.for_each(caught < FEW_TRIPS, lanes, |_, (lane, (mut parts, arrived))| {
            let mut ride = |place: u32, days: u64| {
                let trip = trip_of(place);
                let part = &mut parts[trip / PART_TRIPS / count];
                if part.days.ride(trip, stop_of(place) + 1, days) {
                    set(part.touched, trip % PART_TRIPS);
                }
            };
            for (index, cut) in cuts.iter().enumerate() {
                if count == 1 {
                    for caught in &cut.catches {
                        ride(table.departures.place(caught.position as usize), caught.days);
                    }
                } else {
                    let ByLane { rides, start } = &by_lane[index];
                    rides[start[lane]..start[lane + 1]].iter().for_each(|&(place, days)| ride(place, days));
                }
            }
            for part in &mut parts {
                part.settle(table, found_in, starts, round as u8, arrived);
            }
        });
        // The starts are never changed at
        for arrived in &mut self.arrived {
            starts.stations().for_each(|start| unset(arrived, start));
        }
    }
}

impl ByLane {
    pub(super) fn sort(&mut self, catches: &[Catch], table: &Timetable, lanes: usize) {
        let place = |index: usize| table.departures.place(catches[index].position as usize);
        self.rides.clear();
        self.rides.resize(catches.len(), (0, 0));
        let lane_of = |index| trip_of(place(index)) / PART_TRIPS % lanes;
        sort_into_lanes(&mut self.start, lanes, catches.len(), lane_of,
                        |at, index| self.rides[at] = (place(index), catches[index].days));
    }
}

/// One part's trips in a round, for the thread that changes them.
struct PartRound<'a> {
    first_trip: usize,
    days: DaysPart<'a>,
    reached: &'a mut Part,
    last_first: &'a mut [Piece],
    last_has: &'a mut [u64],
    touched: &'a mut [u64],
}

impl PartRound<'_> {
    /// Settles what the round reached, and lists it by trip.
    fn settle(&mut self, table: &Timetable, found_in: &[AtomicU8], starts: &Starts, round: u8, arrived: &mut [u64]) {
        let Part { pieces, rows, row_start } = &mut *self.reached;
        row_start.push(rows.len());
        for (word, touched) in self.touched.iter_mut().enumerate() {
            let bits = std::mem::take(touched);
            self.last_has[word] = bits;
            for index in bits_of(word, bits) {
                let trip = self.first_trip + index;
                let first_piece = pieces.len();
                self.days.settle(trip, pieces);
                self.last_first[index] = pieces[first_piece];
                let stations = &table.sequence_station[table.trip_stations[trip] as usize..];
                let mut target = 0;
                for piece in &pieces[first_piece..] {
                    for stop in piece.from..piece.to {
                        let station = stations[usize::from(stop)] as usize;
                        if station >= NOT_LEFT as usize {
                            continue;
                        }
                        set(arrived, station);
                        if found_in[station].load(Relaxed) >= round && !starts.contains(station) {
                            found_in[station].store(round, Relaxed);
                            target = stop;
                        }
                    }
                }
                make_room(rows);
                rows.push(Row { first_piece: first_piece as u32, trip: index as u16, target });
            }
        }
    }
}
