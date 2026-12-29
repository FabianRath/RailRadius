//! What the server reads of a finished search (`native`): the found paths' rides as shared labels, in columns.

use crate::search::lists::trip_of;
use crate::search::search::Scratch;
use crate::search::timetable::Timetable;

const NO_LABEL: i32 = -1;

/// The labels of the found paths' rides, and per station where its path's last one is.
#[derive(Default)]
pub struct ResultColumns {
    pub trip: Vec<i32>,
    pub previous: Vec<i32>,
    pub duration_minutes: Vec<i32>,
    pub board_idx: Vec<i16>,
    pub alight_idx: Vec<i16>,
    pub transfers: Vec<u8>,
    pub chosen_start: Vec<i32>,
    pub chosen_labels: Vec<i32>,
}

impl ResultColumns {
    pub fn of(table: &Timetable, scratch: &Scratch) -> ResultColumns {
        let mut columns = ResultColumns { chosen_start: vec![0], ..ResultColumns::default() };
        // Per ride the label of the one before it, which every path with the ride shares
        let mut label_before = vec![NO_LABEL; scratch.rides.len()];
        let mut chain = Vec::new();
        for &path in &scratch.paths {
            // From the last ride back to one whose label before is known, then on
            chain.clear();
            let (mut number, mut transfers) = (path.ride, path.transfers);
            for (ride, left_at) in scratch.rides_back(path) {
                chain.push((number, ride, left_at, transfers));
                if label_before[number as usize] != NO_LABEL {
                    break;
                }
                (number, transfers) = (ride.previous, transfers.wrapping_sub(1));
            }
            let mut previous = chain.last().map_or(NO_LABEL, |&(number, ..)| label_before[number as usize]);
            for &(number, ride, left_at, transfers) in chain.iter().rev() {
                label_before[number as usize] = previous;
                let board = table.departures.place(ride.departure as usize);
                let alight = table.arrivals.place(left_at as usize);
                let trip = table.trip_id[trip_of(board)];
                // The first part of a trip starts at its first stop
                let first_part = (0..=trip_of(board)).rev().take_while(|&part| table.trip_id[part] == trip).last();
                let first_event = table.trip_event[first_part.expect("the trip's own part")];
                let index = |place: u32| (table.event(place) - first_event as usize) as i16;
                columns.trip.push(trip as i32);
                columns.previous.push(previous);
                columns.duration_minutes.push(table.arrival_minute(left_at as usize) - i32::from(ride.start));
                columns.board_idx.push(index(board));
                columns.alight_idx.push(index(alight));
                columns.transfers.push(transfers);
                previous = columns.trip.len() as i32 - 1;
            }
            if previous != NO_LABEL {
                columns.chosen_labels.push(previous);
            }
            columns.chosen_start.push(columns.chosen_labels.len() as i32);
        }
        columns
    }
}
