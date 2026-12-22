//! What a search found (Java's `CompactResult`): per station its paths by ascending transfers, as the labels of the
//! chosen paths and the rides before them. A result with fewer transfers is a view on the same labels.

use std::sync::Arc;

use super::arena::{NONE, ResultLabels, rides_estimated_trip};
use super::journey_days::SoFar;
use crate::days::{Horizon, ServiceDays};
use crate::store::Store;

/// A path's transfers and duration, and whether one of its trains has estimated days (#259).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PathSummary {
    pub transfers: i32,
    pub duration_minutes: i32,
    pub estimated: bool,
}

pub const START_PATH: PathSummary = PathSummary { transfers: 0, duration_minutes: 0, estimated: false };

/// A ride as positions in the store: its trip and the events it is boarded and left at.
#[derive(Clone, Copy, Debug)]
pub struct Ride {
    pub trip: usize,
    pub board_event: usize,
    pub alight_event: usize,
}

/// Per station its chosen labels: positions `start[station]` up to `start[station + 1]`.
pub struct ByStation {
    pub start: Vec<usize>,
    pub labels: Vec<i32>,
}

#[derive(Clone)]
pub struct SearchResult {
    store: Arc<Store>,
    today: i32,
    horizon: Horizon,
    // None for a start the store doesn't know, which finds nothing
    start: Option<usize>,
    labels: Arc<ResultLabels>,
    chosen: Arc<ByStation>,
    max_transfers: i32,
}

impl SearchResult {
    #[allow(clippy::too_many_arguments)]
    pub fn new(store: Arc<Store>, today: i32, horizon: Horizon, start: Option<usize>, labels: ResultLabels,
               chosen: ByStation, max_transfers: i32) -> Self {
        SearchResult {
            store,
            today,
            horizon,
            start,
            labels: Arc::new(labels),
            chosen: Arc::new(chosen),
            max_transfers,
        }
    }

    pub fn store(&self) -> &Store {
        &self.store
    }

    /// The labels of the chosen paths and the rides before them, each station's chosen labels, and the most
    /// transfers a path may have: what Java's `CompactResult` is made of.
    pub fn parts(&self) -> (&ResultLabels, &ByStation, i32) {
        (&self.labels, &self.chosen, self.max_transfers)
    }

    /// The paths with at most this many transfers: exactly the result of a search with that many.
    pub fn with_max_transfers(&self, transfers: i32) -> SearchResult {
        SearchResult { max_transfers: transfers.min(self.max_transfers), ..self.clone() }
    }

    /// Every station with a path and its paths: first the start (None) with its one empty path, then the others by
    /// index.
    pub fn for_each_station(&self, mut action: impl FnMut(Option<usize>, Vec<PathSummary>)) {
        action(None, vec![START_PATH]);
        for station in 0..self.chosen.start.len() - 1 {
            if self.has_path_within(station) {
                action(Some(station), self.paths_of(station));
            }
        }
    }

    /// The rides of the station's path with this many transfers, one of its paths; None is the start.
    pub fn rides(&self, station: Option<usize>, transfers: i32) -> Result<Vec<Ride>, String> {
        Ok(self.rides_to(self.label(station, transfers)?))
    }

    /// The exact days within the horizon on which all the rides run.
    pub fn running_days(&self, rides: &[Ride]) -> ServiceDays {
        rides
            .iter()
            .fold(SoFar::start(), |days, ride| {
                days.with_ride(&self.store, ride.board_event, ride.alight_event, self.today, self.horizon)
            })
            .days
    }

    /// The station's paths by ascending transfers; empty if it has none. Not for the start, whose path is empty.
    pub fn paths_of(&self, station: usize) -> Vec<PathSummary> {
        let labels = &self.labels;
        let mut paths = Vec::new();
        for &label in &self.chosen.labels[self.chosen.start[station]..self.chosen.start[station + 1]] {
            let transfers = i32::from(labels.transfers[label as usize]);
            if transfers > self.max_transfers {
                break;
            }
            paths.push(PathSummary {
                transfers,
                duration_minutes: i32::from(labels.duration_minutes[label as usize]),
                estimated: rides_estimated_trip(label, &labels.trip, &labels.previous, &self.store),
            });
        }
        paths
    }

    // A station's first path has its fewest transfers
    fn has_path_within(&self, station: usize) -> bool {
        let first = self.chosen.start[station];
        first < self.chosen.start[station + 1]
            && i32::from(self.labels.transfers[self.chosen.labels[first] as usize]) <= self.max_transfers
    }

    /// The label of the station's path's last ride, [`NONE`] for the start's empty path (no station index).
    fn label(&self, station: Option<usize>, transfers: i32) -> Result<i32, String> {
        let Some(station) = station else {
            if transfers == 0 {
                return Ok(NONE);
            }
            return Err(format!("No path with {transfers} transfers to the start"));
        };
        if Some(station) == self.start && transfers == 0 {
            return Ok(NONE);
        }
        self.chosen.labels[self.chosen.start[station]..self.chosen.start[station + 1]]
            .iter()
            .copied()
            .find(|&label| {
                i32::from(self.labels.transfers[label as usize]) == transfers && transfers <= self.max_transfers
            })
            .ok_or_else(|| format!("No path with {transfers} transfers to station {station}"))
    }

    /// The rides up to and including the one of the label; none for [`NONE`].
    fn rides_to(&self, last: i32) -> Vec<Ride> {
        let labels = &self.labels;
        let mut rides = Vec::new();
        let mut label = last;
        while label != NONE {
            let trip = labels.trip[label as usize] as usize;
            let first_event = self.store.first_event(trip);
            rides.push(Ride {
                trip,
                board_event: first_event + labels.board_idx[label as usize] as usize,
                alight_event: first_event + labels.alight_idx[label as usize] as usize,
            });
            label = labels.previous[label as usize];
        }
        rides.reverse();
        rides
    }
}
