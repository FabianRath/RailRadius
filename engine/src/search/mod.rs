//! The search (Java's `CompactReachabilitySearch`): one round per transfer on the [`Store`], with rides as labels.
//! It follows the rounds and processing order of docs/architecture/search.md → Search semantics contract, on one
//! thread, so it finds exactly what the server's search finds.

mod arena;
mod candidates;
mod journey_days;
mod limits;
mod progress;
mod result;
mod rides;
mod riding;
mod transfer;
mod window;

use std::sync::Arc;
use std::time::Instant;

use arena::{LabelArena, NONE};
use candidates::StationCandidates;
use journey_days::{LabelDays, choose_regular};
use limits::ProductiveLimits;
use progress::TripProgress;
use rides::RoundRides;
use riding::{RidingState, Round, RoundRiding};
use transfer::{Parameters, RoundContext, TransferRound};

pub use journey_days::describe;
pub use result::{PathSummary, Ride, START_PATH, SearchResult};

use crate::days::{Horizon, Mode};
use crate::store::{Network, Store};
use crate::time::SECONDS_PER_MINUTE;

/// The most transfers a search may make: the browser keeps its search open up to this many (#187).
pub const MAX_TRANSFERS: usize = 5;

/// The days a search boards each trip on, as masks of its horizon: those of its day pattern, and none for a trip its
/// mode doesn't ride (#280).
pub struct TripDays<'a> {
    store: &'a Store,
    pattern_days: Arc<[u64]>,
    mode: Mode,
    pub horizon: Horizon,
}

impl TripDays<'_> {
    pub fn of(&self, trip: usize) -> u64 {
        if self.store.rides_in(self.mode, trip) { self.pattern_days[self.store.day_pattern(trip)] } else { 0 }
    }
}

/// Everything a search writes, sized for one store and kept for the next search.
pub struct Scratch {
    labels: LabelArena,
    progress: TripProgress,
    rides: RoundRides,
    candidates: StationCandidates,
    days: LabelDays,
    transfer_round: TransferRound,
    round_stations: Vec<usize>,
    path_minutes: Vec<i32>,
    // The labels of the paths chosen so far, each with its station
    chosen: Vec<(usize, i32)>,
    limits: ProductiveLimits,
    riding: RoundRiding,
}

impl Scratch {
    pub fn new(store: &Store) -> Scratch {
        Scratch {
            labels: LabelArena::default(),
            progress: TripProgress::new(store),
            rides: RoundRides::default(),
            candidates: StationCandidates::new(store.station_count()),
            days: LabelDays::default(),
            transfer_round: TransferRound::default(),
            round_stations: Vec::new(),
            path_minutes: vec![i32::MAX; store.station_count()],
            chosen: Vec::new(),
            limits: ProductiveLimits::new(store),
            riding: RoundRiding::default(),
        }
    }

    fn start_search(&mut self) {
        self.labels.clear();
        self.rides.clear();
        self.progress.start_search();
        self.candidates.clear();
        self.days.clear();
        self.round_stations.clear();
        self.chosen.clear();
        self.path_minutes.fill(i32::MAX);
    }

}

/// A search going round by round, one per transfer count up to its max transfers. Rounds never change the paths of
/// earlier ones, so its result after a round is exactly that of a search with that many transfers.
pub struct RoundSearch {
    store: Arc<Store>,
    scratch: Scratch,
    start: Option<usize>,
    network: Network,
    max_transfers: usize,
    pattern_days: Arc<[u64]>,
    mode: Mode,
    horizon: Horizon,
    today: i32,
    parameters: Parameters,
    finished_rounds: usize,
    // The server's backstop (S33): past it, no round runs and the search is stopped. The browser has none
    deadline: Option<Instant>,
    stopped: bool,
}

impl RoundSearch {
    /// Starts a search from the station (None for a start the store doesn't know: it finds nothing), in the mode
    /// and over the horizon, on a scratch made for this store.
    #[allow(clippy::too_many_arguments)]
    pub fn start(store: Arc<Store>, pattern_days: Arc<[u64]>, mut scratch: Scratch, start: Option<usize>,
                 max_transfers: usize, min_wait_minutes: i32, max_wait_minutes: i32, mode: Mode, horizon: Horizon,
                 today: i32) -> Result<RoundSearch, String> {
        if mode == Mode::Network {
            return Err("No timed search in the network mode".to_string());
        }
        let network = start.map_or_else(Network::default, |station| store.network_of(station));
        scratch.start_search();
        Ok(RoundSearch {
            store,
            scratch,
            start,
            network,
            max_transfers,
            pattern_days,
            mode,
            horizon,
            today,
            parameters: Parameters {
                min_wait_seconds: min_wait_minutes * SECONDS_PER_MINUTE,
                max_wait_seconds: max_wait_minutes * SECONDS_PER_MINUTE,
            },
            finished_rounds: 0,
            deadline: None,
            stopped: false,
        })
    }

    /// Stops the search at the next check after this instant: before a round's boardings and before its riding.
    pub fn stop_after(&mut self, deadline: Instant) {
        self.deadline = Some(deadline);
    }

    /// True once the search ran past its deadline: it found nothing then, and runs no round. Its scratch is still
    /// fit for the next search.
    pub fn stopped(&self) -> bool {
        self.stopped
    }

    /// Gives back the scratch for the next search.
    pub fn into_scratch(self) -> Scratch {
        self.scratch
    }

    /// Rounds run so far: the next one is for this many transfers.
    pub fn finished_rounds(&self) -> usize {
        self.finished_rounds
    }

    pub fn has_next_round(&self) -> bool {
        !self.stopped
            && (self.finished_rounds == 0 || self.finished_rounds <= self.max_transfers && self.scratch.rides.len() > 0)
    }

    /// Runs the next round and hands `round_paths` the path it added to each station it added one to, by station
    /// index; false if no round is left.
    pub fn next_round(&mut self, round_paths: impl FnOnce(Vec<(usize, PathSummary)>)) -> bool {
        if !self.has_next_round() {
            return false;
        }
        let transfers = self.finished_rounds;
        let store = Arc::clone(&self.store);
        let trip_days = TripDays {
            store: &store,
            pattern_days: Arc::clone(&self.pattern_days),
            mode: self.mode,
            horizon: self.horizon,
        };
        if transfers == 0 {
            self.ride_from_start(&store, &trip_days);
        } else if self.past_deadline() || !self.transfer_round(&store, &trip_days, transfers) {
            self.stopped = true;
            return false;
        }
        self.finish_round(&store, transfers, round_paths);
        self.finished_rounds += 1;
        true
    }

    /// The paths of the rounds so far; once no round is left, those of every count up to its max transfers.
    pub fn result(&mut self) -> SearchResult {
        assert!(self.finished_rounds > 0, "No round ran");
        let scratch = &mut self.scratch;
        // The next round boards from the last one's rides
        let rides = &scratch.rides;
        trim_arena(&mut scratch.labels, &mut scratch.chosen, |labels| rides.keep_boarded_from(labels));
        scratch.rides.remap_boarded_from(&scratch.labels);
        let max_transfers = if self.has_next_round() { self.finished_rounds - 1 } else { self.max_transfers };
        SearchResult::new(Arc::clone(&self.store), self.today, self.horizon, self.start,
                          self.scratch.labels.result_labels(), self.chosen_by_station(), max_transfers as i32)
    }

    /// Round 0: every trip leaving the start, on its days from today on.
    fn ride_from_start(&mut self, store: &Store, trip_days: &TripDays) {
        let Some(start) = self.start else { return };
        let riding = &mut self.scratch.riding;
        riding.clear();
        for position in store.departures_start(start)..store.departures_end(start) {
            let event = store.departure_event_at(position);
            if trip_days.of(store.trip_of(event)) != 0 {
                riding.add(event, 0, 0, NONE);
            }
        }
        self.ride_all(store, trip_days, 0);
    }

    /// Boards each station's departures from the arrivals of the previous round's rides, within the round's limits,
    /// and rides them. Before riding, the arena drops every label no later round reads. False if it stopped before
    /// riding, past the deadline.
    fn transfer_round(&mut self, store: &Store, trip_days: &TripDays, transfers: usize) -> bool {
        let start = self.start.expect("a round after the first one has a start");
        let scratch = &mut self.scratch;
        // Limits count the rounds the most transfers allow, not this search's: a search with fewer finds exactly
        // the first rounds of one with more
        scratch.limits.compute(store, start, self.network, &scratch.candidates, MAX_TRANSFERS - transfers,
                               scratch.rides.record_count());
        let context = RoundContext {
            store,
            progress: &scratch.progress,
            rides: &scratch.rides,
            limits: &scratch.limits,
            trip_days,
            parameters: &self.parameters,
        };
        let mut stations = scratch.transfer_round.boardings(&context, start, self.network);
        let (transfer_round, rides) = (&scratch.transfer_round, &scratch.rides);
        trim_arena(&mut scratch.labels, &mut scratch.chosen,
                   |labels| transfer_round.keep_boarded_from(&stations, rides, labels));
        transfer_round.label_boarded_from(&mut stations, store, rides, &mut scratch.labels);
        scratch.riding.add_all(stations);
        // Riding takes most of a round, so a round that runs far over stops here too
        if self.past_deadline() {
            return false;
        }
        self.ride_all(store, trip_days, transfers);
        true
    }

    fn past_deadline(&self) -> bool {
        self.deadline.is_some_and(|deadline| Instant::now() >= deadline)
    }

    /// Rides the round's boardings; the next round boards from their rows.
    fn ride_all(&mut self, store: &Store, trip_days: &TripDays, transfers: usize) {
        let scratch = &mut self.scratch;
        let round = Round {
            start_station: self.start.unwrap_or(usize::MAX),
            network: self.network,
            transfers,
            max_transfers: self.max_transfers,
            trip_days,
        };
        scratch.riding.ride_all(store, &round, RidingState {
            progress: &mut scratch.progress,
            labels: &mut scratch.labels,
            candidates: &mut scratch.candidates,
            round_stations: &mut scratch.round_stations,
            rides: &mut scratch.rides,
        });
    }

    /// Chooses the path with this many transfers of each station the round reached, among its candidates. A path
    /// that is not faster than the chosen one with fewer transfers is left out.
    fn finish_round(&mut self, store: &Store, transfers: usize, round_paths: impl FnOnce(Vec<(usize, PathSummary)>)) {
        let scratch = &mut self.scratch;
        let stations = std::mem::take(&mut scratch.round_stations);
        // The chooser compares the days of candidates only where a station has more than one
        let candidates: Vec<Vec<i32>> = stations.iter().map(|&station| scratch.candidates.labels(station)).collect();
        for station_candidates in candidates.iter().filter(|labels| labels.len() >= 2) {
            for &label in station_candidates {
                scratch.days.request(label, &mut scratch.labels);
            }
        }
        scratch.days.resolve(&mut scratch.labels, store, self.today, self.horizon);
        let mut added = Vec::new();
        for (&station, station_candidates) in stations.iter().zip(&candidates) {
            if station_candidates.is_empty() {
                continue;
            }
            let (labels, days) = (&scratch.labels, &scratch.days);
            let chosen = choose_regular(station_candidates, |label| days.days(label, labels).clone(),
                                        |label| labels.duration_minutes(label));
            let minutes = labels.duration_minutes(chosen);
            if minutes >= scratch.path_minutes[station] {
                continue;
            }
            scratch.path_minutes[station] = minutes;
            scratch.chosen.push((station, chosen));
            added.push((station, PathSummary {
                transfers: transfers as i32,
                duration_minutes: minutes,
                estimated: labels.rides_estimated_trip(chosen, store),
            }));
        }
        scratch.round_stations = stations;
        scratch.round_stations.clear();
        scratch.candidates.end_round();
        if !added.is_empty() {
            round_paths(added);
        }
    }

    /// Each station's chosen labels in the order they were chosen, which is by ascending transfers.
    fn chosen_by_station(&self) -> result::ByStation {
        let station_count = self.store.station_count();
        let mut start = vec![0usize; station_count + 1];
        for &(station, _) in &self.scratch.chosen {
            start[station + 1] += 1;
        }
        for station in 0..station_count {
            start[station + 1] += start[station];
        }
        let mut labels = vec![0; self.scratch.chosen.len()];
        let mut next = start.clone();
        for &(station, label) in &self.scratch.chosen {
            labels[next[station]] = label;
            next[station] += 1;
        }
        result::ByStation { start, labels }
    }
}

/// Drops every label that keep doesn't mark, that no chosen path ends with, and that is no ride before one of those.
/// The chosen paths move to their new labels.
fn trim_arena(labels: &mut LabelArena, chosen: &mut [(usize, i32)], keep: impl FnOnce(&mut LabelArena)) {
    labels.start_trim();
    for &(_, label) in chosen.iter() {
        labels.keep_with_earlier_rides(label);
    }
    keep(labels);
    labels.trim();
    for (_, label) in chosen.iter_mut() {
        *label = labels.trimmed_index(*label);
    }
}
