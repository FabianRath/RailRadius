//! The search: one round per transfer on the [`Store`], with rides as labels. It follows the rounds and processing
//! order of docs/architecture/search.md → Search semantics contract. Large rounds spread their work over the
//! search's threads ([`parallel`]); results never depend on them.

mod arena;
mod candidates;
mod journey_days;
mod limits;
#[cfg(test)]
mod oracle;
mod parallel;
mod progress;
#[cfg(test)]
pub mod random;
mod result;
mod rides;
mod riding;
mod transfer;
mod window;

use std::sync::Arc;
use std::time::Instant;

use arena::LabelArena;
use candidates::StationCandidates;
use journey_days::LabelDays;
use limits::ProductiveLimits;
use parallel::Workers;
use progress::TripProgress;
use rides::RoundRides;
use riding::{RidingState, Round, RoundRiding};
use transfer::{Parameters, RoundContext, TransferRound};

pub use candidates::MAX_SLOWER_MINUTES;
pub use journey_days::{MIN_DAY_SHARE_DIVISOR, describe};
use journey_days::{choose_regular, surely_regular};
pub use result::{PathSummary, Ride, START_PATH, SearchResult};

use crate::days::{HORIZON_DAYS, Horizon, Mode};
use crate::store::{Network, Store};
use crate::time::SECONDS_PER_MINUTE;

/// The most transfers a search may make: the browser keeps its search open up to this many (#187).
pub const MAX_TRANSFERS: usize = 5;

// A round after fewer stop arrivals takes less time than starting threads for it saves
const MIN_ARRIVALS_FOR_THREADS: usize = 5_000;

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
    threads: usize,
    min_arrivals_for_threads: usize,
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
        let within_four_weeks = horizon == Horizon::FourWeeks && !network.runs_every_day;
        scratch.days.start_search(within_four_weeks.then(|| store.day_patterns.dates_from(today)));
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
            threads: 1,
            min_arrivals_for_threads: MIN_ARRIVALS_FOR_THREADS,
            deadline: None,
            stopped: false,
        })
    }

    /// Spreads the work of large rounds over this many threads, the calling one included; by default over that one.
    pub fn use_threads(&mut self, threads: usize) {
        self.threads = threads;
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
        let large = transfers > 0 && self.scratch.rides.record_count() >= self.min_arrivals_for_threads;
        let workers = Workers::new(if large { self.threads } else { 1 });
        if transfers == 0 {
            self.ride_from_start(&store, &trip_days, workers);
        } else if self.past_deadline() || !self.transfer_round(&store, &trip_days, transfers, workers) {
            self.stopped = true;
            return false;
        }
        self.finish_round(&store, transfers, workers, round_paths);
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
    fn ride_from_start(&mut self, store: &Store, trip_days: &TripDays, workers: Workers) {
        let Some(start) = self.start else { return };
        let events = (store.departures_start(start)..store.departures_end(start))
            .map(|position| store.departure_event_at(position))
            .filter(|&event| trip_days.of(store.trip_of(event)) != 0);
        self.scratch.riding.start_with(store, events);
        self.ride_all(store, trip_days, 0, workers);
    }

    /// Boards each station's departures from the arrivals of the previous round's rides, within the round's limits,
    /// and rides them. Before riding, the arena drops every label no later round reads. False if it stopped before
    /// riding, past the deadline.
    fn transfer_round(&mut self, store: &Store, trip_days: &TripDays, transfers: usize, workers: Workers) -> bool {
        let start = self.start.expect("a round after the first one has a start");
        let scratch = &mut self.scratch;
        // Limits count the rounds the most transfers allow, not this search's: a search with fewer finds exactly
        // the first rounds of one with more
        scratch.limits.compute(store, start, self.network, &scratch.candidates, MAX_TRANSFERS - transfers,
                               scratch.rides.record_count(), workers);
        let context = RoundContext {
            store,
            progress: &scratch.progress,
            rides: &scratch.rides,
            limits: &scratch.limits,
            trip_days,
            parameters: &self.parameters,
            workers,
        };
        scratch.transfer_round.choose_boardings(&context, start, self.network);
        let (transfer_round, rides) = (&mut scratch.transfer_round, &scratch.rides);
        trim_arena(&mut scratch.labels, &mut scratch.chosen,
                   |labels| transfer_round.keep_boarded_from(rides, labels));
        transfer_round.label_boarded_from(store, rides, &mut scratch.labels);
        scratch.riding.set_all(transfer_round.parts(), workers);
        // Riding takes most of a round, so a round that runs far over stops here too
        if self.past_deadline() {
            return false;
        }
        self.ride_all(store, trip_days, transfers, workers);
        true
    }

    fn past_deadline(&self) -> bool {
        self.deadline.is_some_and(|deadline| Instant::now() >= deadline)
    }

    /// Rides the round's boardings; the next round boards from their rows.
    fn ride_all(&mut self, store: &Store, trip_days: &TripDays, transfers: usize, workers: Workers) {
        let scratch = &mut self.scratch;
        let round = Round {
            start_station: self.start.unwrap_or(usize::MAX),
            network: self.network,
            transfers,
            max_transfers: self.max_transfers,
            trip_days,
            workers,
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
    fn finish_round(&mut self, store: &Store, transfers: usize, workers: Workers,
                    round_paths: impl FnOnce(Vec<(usize, PathSummary)>)) {
        let scratch = &mut self.scratch;
        let stations = std::mem::take(&mut scratch.round_stations);
        let labels = &scratch.labels;
        // The chooser compares the exact days of candidates only where a station has more than one, and they matter
        let candidates: Vec<Vec<i32>> = stations
            .iter()
            .map(|&station| {
                let candidates = scratch.candidates.labels(station);
                let surely_chosen = scratch.days.within_four_weeks().then(|| {
                    surely_regular(&candidates, HORIZON_DAYS as u32, |label| labels.horizon_days(label).count_ones(),
                                   |label| labels.duration_minutes(label))
                });
                surely_chosen.flatten().map_or(candidates, |chosen| vec![chosen])
            })
            .collect();
        for station_candidates in candidates.iter().filter(|labels| labels.len() >= 2) {
            for &label in station_candidates {
                scratch.days.request(label, &mut scratch.labels);
            }
        }
        scratch.days.resolve(&mut scratch.labels, store, self.today, self.horizon, workers);
        let (labels, days) = (&scratch.labels, &scratch.days);
        let chosen = workers.map(stations.len(), |i| {
            (!candidates[i].is_empty()).then(|| {
                choose_regular(&candidates[i], |label| days.day_count(label, labels),
                               |label| labels.duration_minutes(label))
            })
        });
        let mut added = Vec::new();
        for (&station, chosen) in stations.iter().zip(chosen) {
            let Some(chosen) = chosen else { continue };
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

#[cfg(test)]
pub mod tests {
    use super::random::Random;
    use super::*;
    use crate::days::{DayPatterns, ServiceDays};
    use crate::store::Parts;
    use crate::time::NO_LEG;

    const SEED: u64 = 341;
    pub const STATIONS: usize = 300;
    const TRIPS: usize = 3_000;
    const STOPS_PER_TRIP: usize = 6;
    const LONGEST_HOP: u64 = 4;
    pub const TODAY: i32 = 20_000;
    const STARTS: usize = 8;

    /// Trips that hop along a line of stations, either way, at random times and on random days: far stations take
    /// several transfers, and rides overtake each other, tie and leave days that only slower ones run on.
    fn random_store() -> Store {
        Store::new(random_parts(SEED)).unwrap()
    }

    pub fn random_parts(seed: u64) -> Parts {
        let mut random = Random(seed);
        let patterns: Vec<ServiceDays> =
            (0..12).map(|_| ServiceDays::new(TODAY / 64, vec![random.below(u64::MAX); 2])).collect();
        let (mut ev_station, mut ev_dep_sec, mut ev_arr_sec) = (Vec::new(), Vec::new(), Vec::new());
        let mut trip_day_pattern = Vec::new();
        for _ in 0..TRIPS {
            let mut seconds = random.below(1_440) as i32 * 60;
            let mut station = random.below(STATIONS as u64) as usize;
            let backwards = random.below(2) == 1;
            for stop in 0..STOPS_PER_TRIP {
                ev_station.push(station as i32);
                ev_arr_sec.push(if stop == 0 { NO_LEG } else { seconds });
                seconds += 60;
                ev_dep_sec.push(if stop == STOPS_PER_TRIP - 1 { NO_LEG } else { seconds });
                seconds += 60 * (5 + random.below(40) as i32);
                let hop = 1 + random.below(LONGEST_HOP) as usize;
                station = (station + if backwards { STATIONS - hop } else { hop }) % STATIONS;
            }
            trip_day_pattern.push(random.below(patterns.len() as u64) as i32);
        }
        let event_count = ev_station.len();
        Parts {
            station_count: STATIONS,
            trip_first_event: (0..=TRIPS).map(|trip| (trip * STOPS_PER_TRIP) as i32).collect(),
            ev_station,
            ev_dep_sec,
            ev_arr_sec,
            // About one stop in 16 each
            no_boarding: random_words(&mut random, event_count),
            no_alighting: random_words(&mut random, event_count),
            day_patterns: DayPatterns::new(patterns),
            trip_day_pattern,
            trip_quality: vec![0; TRIPS],
            regular_departure: vec![u64::MAX; event_count.div_ceil(64)],
        }
    }

    /// A bit per event, set for about one in 16.
    fn random_words(random: &mut Random, event_count: usize) -> Vec<u64> {
        (0..event_count.div_ceil(64))
            .map(|_| (0..4).fold(u64::MAX, |word, _| word & (random.below(1 << 32) << 32 | random.below(1 << 32))))
            .collect()
    }

    pub fn search(store: &Arc<Store>, scratch: Scratch, start: usize, max_transfers: usize) -> RoundSearch {
        let masks = store.day_patterns.horizon_masks(Horizon::FourWeeks, TODAY).into();
        RoundSearch::start(Arc::clone(store), masks, scratch, Some(start), max_transfers, 0, 180, Mode::Live,
                           Horizon::FourWeeks, TODAY).unwrap()
    }

    /// Every round's paths in their order and every column of the result.
    fn found(mut search: RoundSearch) -> (String, Scratch) {
        let mut found = String::new();
        while search.next_round(|paths| found.push_str(&format!("{paths:?}\n"))) {}
        let result = search.result();
        let (labels, chosen, _) = result.parts();
        found.push_str(&format!("{:?} {:?} {:?} {:?} {:?} {:?} {:?} {:?}", labels.trip, labels.previous,
                                labels.duration_minutes, labels.board_idx, labels.alight_idx, labels.transfers,
                                chosen.start, chosen.labels));
        (found, search.into_scratch())
    }

    #[test]
    fn a_search_finds_exactly_the_same_on_any_number_of_threads() {
        let store = Arc::new(random_store());
        let (mut alone, mut together) = (Scratch::new(&store), Scratch::new(&store));
        for start in 0..STARTS {
            let expected;
            (expected, alone) = found(search(&store, alone, start, MAX_TRANSFERS));
            assert_eq!(expected.lines().count(), MAX_TRANSFERS + 2, "Not every round added paths");
            for threads in [2, 5] {
                let on_threads;
                let mut search = search(&store, together, start, MAX_TRANSFERS);
                search.use_threads(threads);
                // Even the smallest round
                search.min_arrivals_for_threads = 0;
                (on_threads, together) = found(search);
                assert!(on_threads == expected, "Start {start} differs on {threads} threads");
            }
        }
    }

    #[test]
    fn no_ride_boards_or_leaves_where_passengers_may_not() {
        let store = Arc::new(random_store());
        let mut scratch = Scratch::new(&store);
        let mut rides = 0;
        for start in 0..STARTS {
            let mut search = search(&store, scratch, start, MAX_TRANSFERS);
            while search.next_round(|_| ()) {}
            let result = search.result();
            let labels = result.parts().0;
            for label in 0..labels.trip.len() {
                let first_event = store.first_event(labels.trip[label] as usize);
                assert!(store.may_board(first_event + labels.board_idx[label] as usize));
                assert!(store.may_alight(first_event + labels.alight_idx[label] as usize));
                rides += 1;
            }
            scratch = search.into_scratch();
        }
        assert!(rides > 0);
    }

    #[test]
    fn a_four_week_search_chooses_what_the_interned_exact_days_of_every_candidate_choose() {
        let store = Arc::new(random_store());
        for start in 0..STARTS {
            let within_four_weeks = search(&store, Scratch::new(&store), start, MAX_TRANSFERS);
            let mut any_days = search(&store, Scratch::new(&store), start, MAX_TRANSFERS);
            assert!(within_four_weeks.scratch.days.within_four_weeks());
            any_days.scratch.days.start_search(None);
            assert!(found(within_four_weeks).0 == found(any_days).0, "Start {start} differs");
        }
    }
}
