//! The browser engine (#7, #12): the search on the browser's timetable file of one region (#258), and the last search's
//! paths for its stations' rides.

use std::fmt::Write;

use crate::data_file;
use crate::days::{Horizon, Mode};
use crate::fast::build::build;
use crate::fast::lists::trip_of;
use crate::fast::search::{Path, Query, Scratch, Search};
use crate::fast::timetable::Timetable;
use crate::stations::Stations;
use crate::time::parse_date;

// The most changes and the longest wait at one that the API allows
const MAX_TRANSFERS: i32 = 5;
const MAX_TRANSFER_WAIT_MINUTES: i32 = 360;
// The page's value for no journey limit
const NO_JOURNEY_LIMIT: i32 = i32::MAX;
// From so many changes on, a search that has to know every change before its first minutes is preceded by one without
// any, under 1 ms, whose stations show at once
const DIRECT_FIRST_FROM_TRANSFERS: usize = 2;
// What a load takes beside the file, per event of the file, and what the first search does at least
const LOADED_BYTES_PER_EVENT: usize = 14;
const SEARCH_BYTES: usize = 16 << 20;
// The page searches on one thread
const THREADS: usize = 1;

/// What a request asks for.
#[derive(Clone, PartialEq)]
pub struct Options {
    start_id: String,
    max_transfers: usize,
    min_wait_minutes: i32,
    max_wait_minutes: i32,
    mode: Mode,
    horizon: Horizon,
    max_journey_minutes: Option<i32>,
}

/// A station a search shows, by its number in the region, and what it shows of its path.
pub struct Found {
    pub station: u32,
    pub transfers: u8,
    pub minutes: u16,
    pub estimated: bool,
}

#[derive(Default)]
pub struct Engine {
    loaded: Option<Loaded>,
}

/// One region's file, its timetable for the last search's mode and horizon, and that search.
struct Loaded {
    // For the timetable of another mode or horizon
    file: Vec<u8>,
    today: i32,
    stations: Stations,
    // None only after one could not be built
    timetable: Option<(Mode, Timetable)>,
    scratch: Option<Scratch>,
    // The search whose paths the scratch holds, and how many changes the last request asked for of it
    searched: Option<Options>,
    shown_transfers: usize,
}

impl Options {
    /// The options as a request names them; fails beyond the API's bounds.
    #[allow(clippy::too_many_arguments)]
    pub fn parse(start_id: &str, max_transfers: i32, min_wait_minutes: i32, max_wait_minutes: i32, mode: &str,
                 horizon: &str, max_journey_minutes: i32) -> Result<Options, String> {
        let (mode, horizon) = (Mode::parse(mode)?, Horizon::parse(horizon)?);
        if mode == Mode::Network {
            return Err("No timed search in the network mode".to_string());
        }
        if !(0..=MAX_TRANSFERS).contains(&max_transfers) {
            return Err(format!("Changes must be between 0 and {MAX_TRANSFERS}"));
        }
        if min_wait_minutes < 0 || min_wait_minutes > max_wait_minutes || max_wait_minutes > MAX_TRANSFER_WAIT_MINUTES {
            return Err(format!("The wait at changes must be between 0 and {MAX_TRANSFER_WAIT_MINUTES} minutes, the \
                                minimum not above the maximum"));
        }
        Ok(Options {
            start_id: start_id.to_string(),
            max_transfers: max_transfers as usize,
            min_wait_minutes,
            max_wait_minutes,
            mode,
            horizon,
            max_journey_minutes: Some(max_journey_minutes).filter(|&minutes| minutes != NO_JOURNEY_LIMIT),
        })
    }

    /// Whether a search with the other options found all of this one's paths.
    fn is_part_of(&self, other: &Options) -> bool {
        self.max_transfers <= other.max_transfers
            && Options { max_transfers: other.max_transfers, ..self.clone() } == *other
    }
}

impl Engine {
    /// Loads an unzipped browser timetable file in place of the one loaded before, which it drops first, so two regions
    /// are never in memory at once; today (yyyy-mm-dd) says which days are past.
    pub fn load(&mut self, file: Vec<u8>, today: &str) -> Result<(), String> {
        self.loaded = None;
        let today = parse_date(today)?;
        let data = data_file::read(&file)?;
        grow_memory(data.trips.event_count() * LOADED_BYTES_PER_EVENT);
        let stations = Stations::new(data.stations.len(), data.stations.text_bytes(), data.stations.iter())?;
        let table = build(&data.trips, today, Mode::Live, Horizon::FourWeeks)?;
        drop(data.trips);
        let timetable = Some((Mode::Live, table));
        self.loaded =
            Some(Loaded { file, today, stations, timetable, scratch: None, searched: None, shown_transfers: 0 });
        Ok(())
    }

    /// Searches as the server's stream does: `on_round` gets the stations each round shows for the first time, or all
    /// at once if the last search found them. Answers how many it showed in all.
    pub fn search(&mut self, options: Options, on_round: &mut dyn FnMut(&[Found])) -> Result<usize, String> {
        self.loaded()?.search(options, on_round)
    }

    /// The rides of the path the last search showed for the station, as JSON, for its journey from the server.
    pub fn rides(&mut self, station_id: &str) -> Result<String, String> {
        self.loaded()?.rides(station_id)
    }

    /// The loaded region's stations as JSON, in the order [`Found`] numbers them.
    pub fn stations(&mut self) -> Result<String, String> {
        Ok(self.loaded()?.stations.all())
    }

    fn loaded(&mut self) -> Result<&mut Loaded, String> {
        self.loaded.as_mut().ok_or_else(|| "No timetable loaded".to_string())
    }
}

impl Loaded {
    fn search(&mut self, options: Options, on_round: &mut dyn FnMut(&[Found])) -> Result<usize, String> {
        self.shown_transfers = options.max_transfers;
        if self.searched.as_ref().is_some_and(|searched| options.is_part_of(searched)) {
            return Ok(self.show_known(on_round));
        }
        self.searched = None;
        let Some(start) = self.stations.index_of(&options.start_id) else { return Ok(0) };
        self.prepare(options.mode, options.horizon)?;
        let query = Query {
            start,
            min_wait_minutes: options.min_wait_minutes,
            max_wait_minutes: options.max_wait_minutes,
            max_transfers: options.max_transfers,
            max_journey_minutes: options.max_journey_minutes,
        };
        let (_, table) = self.timetable.as_ref().expect("a timetable just prepared");
        let scratch = self.scratch.get_or_insert_with(|| {
            grow_memory(SEARCH_BYTES);
            Scratch::new(table, THREADS)
        });
        let mut shown_rounds = 0;
        if query.finds_wanted_first(table) && query.max_transfers >= DIRECT_FIRST_FROM_TRANSFERS {
            run(table, scratch, Query { max_transfers: 0, ..query }, 0, on_round);
            shown_rounds = 1;
        }
        let total = run(table, scratch, query, shown_rounds, on_round);
        self.searched = Some(options);
        Ok(total)
    }

    /// Builds the mode's and horizon's timetable in place of another one.
    fn prepare(&mut self, mode: Mode, horizon: Horizon) -> Result<(), String> {
        if self.timetable.as_ref().is_some_and(|(built, table)| (*built, table.horizon) == (mode, horizon)) {
            return Ok(());
        }
        // Never two in memory at once
        (self.scratch, self.timetable) = (None, None);
        let table = build(&data_file::read(&self.file)?.trips, self.today, mode, horizon)?;
        self.timetable = Some((mode, table));
        Ok(())
    }

    fn show_known(&self, on_round: &mut dyn FnMut(&[Found])) -> usize {
        let Some(((_, table), scratch)) = self.timetable.as_ref().zip(self.scratch.as_ref()) else { return 0 };
        let found: Vec<Found> = (0..table.station_count)
            .filter_map(|station| Some((station as u32, scratch.path(station, self.shown_transfers)?)))
            .map(|(station, path)| shown(table, scratch, station, path)).collect();
        if !found.is_empty() {
            on_round(&found);
        }
        found.len()
    }

    fn rides(&self, station_id: &str) -> Result<String, String> {
        let searched = self.searched.as_ref().ok_or("No search ran")?;
        let ((_, table), scratch) = self.timetable.as_ref().zip(self.scratch.as_ref()).ok_or("No search ran")?;
        if station_id == searched.start_id {
            return Ok("[]".to_string());
        }
        let path = self.stations.index_of(station_id).and_then(|station| scratch.path(station, self.shown_transfers))
            .ok_or_else(|| format!("Not shown: {station_id}"))?;
        let mut rides: Vec<(u32, u32)> = scratch.rides_back(path).map(|(ride, left_at)| {
            (table.departures.place(ride.departure as usize), table.arrivals.place(left_at as usize))
        }).collect();
        rides.reverse();
        let mut json = String::from("[");
        for (board, alight) in rides {
            if json.len() > 1 {
                json.push(',');
            }
            let _ = write!(json, "{{\"trip\":{},\"boardEvent\":{},\"alightEvent\":{}}}", table.trip_id[trip_of(board)],
                           table.event(board), table.event(alight));
        }
        json.push(']');
        Ok(json)
    }
}

/// Searches, and shows what the rounds after the first so many find. Answers how many stations all of them found.
fn run(table: &Timetable, scratch: &mut Scratch, query: Query, shown_rounds: usize,
       on_round: &mut dyn FnMut(&[Found])) -> usize {
    let mut search = Search::start(table, scratch, query);
    let mut total = 0;
    while search.has_next_round() {
        let is_shown = search.round < shown_rounds;
        let found = search.next_round();
        total += found.len();
        if !is_shown && !found.is_empty() {
            let scratch = &*search.scratch;
            let found: Vec<Found> = found.iter()
                .map(|&station| shown(table, scratch, station, scratch.paths[station as usize])).collect();
            on_round(&found);
        }
    }
    search.finish();
    total
}

fn shown(table: &Timetable, scratch: &Scratch, station: u32, path: Path) -> Found {
    Found { station, transfers: path.transfers, minutes: path.minutes, estimated: scratch.is_estimated(table, path) }
}

/// Grows the memory by so much at once and gives it back to the allocator: in the browser every growth takes about a
/// millisecond, however small it is.
fn grow_memory(bytes: usize) {
    if cfg!(target_arch = "wasm32") {
        drop(std::hint::black_box(Vec::<u8>::with_capacity(bytes)));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn options_out_of_the_apis_bounds_are_refused() {
        let is_fine = |max_transfers, min_wait, max_wait, mode, horizon| {
            Options::parse("a", max_transfers, min_wait, max_wait, mode, horizon, NO_JOURNEY_LIMIT).is_ok()
        };
        assert!(!is_fine(6, 0, 180, "live", "4w"));
        assert!(!is_fine(2, 30, 20, "live", "4w"));
        assert!(!is_fine(2, 0, 361, "live", "4w"));
        assert!(!is_fine(2, 0, 180, "fast", "4w"));
        assert!(!is_fine(2, 0, 180, "network", "4w"));
        assert!(!is_fine(2, 0, 180, "live", "8w"));
        assert!(is_fine(5, 0, 360, "theoretical", "all"));
    }
}
