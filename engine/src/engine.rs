//! The browser engine (#7, #12): the search on the browser's timetable file of one region (#258), and the last search's
//! paths for its stations' rides.

use crate::data_file;
use crate::days::{Horizon, Mode};
use crate::quick;
use crate::search::build::build;
use crate::search::lists::trip_of;
use crate::search::search::{Query, Rounds, Scratch};
use crate::search::timetable::Timetable;
use crate::stations;
use crate::time::parse_date;

// The most changes and the longest wait at one that the API allows
const MAX_TRANSFERS: i32 = 10;
const MAX_TRANSFER_WAIT_MINUTES: i32 = 360;
// The page's and the server's value for no journey limit
pub const NO_JOURNEY_LIMIT: i32 = i32::MAX;
// What a load takes beside the file, per event of the file, and what the first search does at least
const LOADED_BYTES_PER_EVENT: usize = 14;
const SEARCH_BYTES: usize = 16 << 20;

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

pub struct Engine {
    loaded: Option<Loaded>,
    // The calling one included
    threads: usize,
}

impl Default for Engine {
    fn default() -> Engine {
        Engine { loaded: None, threads: 1 }
    }
}

/// One region's file, its timetable for the last search's mode and horizon, and that search.
struct Loaded {
    threads: usize,
    // Its stations, and the timetable of another mode or horizon, are read from it when asked for
    file: Vec<u8>,
    today: i32,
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
            max_journey_minutes: journey_limit(max_journey_minutes),
        })
    }

    /// Whether a search with the other options found all of this one's paths.
    fn is_part_of(&self, other: &Options) -> bool {
        self.max_transfers <= other.max_transfers
            && Options { max_transfers: other.max_transfers, ..self.clone() } == *other
    }
}

impl Engine {
    /// Searches on this many threads from the next load on.
    pub fn use_threads(&mut self, threads: usize) {
        self.threads = threads;
    }

    /// Loads an unzipped quick file (`quick`) in place of the one loaded before, which it drops first, so two regions
    /// are never in memory at once; today (yyyy-mm-dd) says which days are past.
    pub fn load(&mut self, file: Vec<u8>, today: &str) -> Result<(), String> {
        self.loaded = None;
        // The quick file goes as soon as it is unpacked, before the timetable takes its memory
        self.load_unpacked(quick::unpack(&{ file })?, today)
    }

    /// As [`load`](Self::load), of the browser timetable file itself, as the page keeps it or an update makes it.
    pub fn load_unpacked(&mut self, file: Vec<u8>, today: &str) -> Result<(), String> {
        self.loaded = None;
        let today = parse_date(today)?;
        let trips = data_file::read(&file)?;
        grow_memory(trips.event_count() * LOADED_BYTES_PER_EVENT);
        let table = build(&trips, today, Mode::Live, Horizon::FourWeeks)?;
        drop(trips);
        let timetable = Some((Mode::Live, table));
        self.loaded = Some(Loaded {
            threads: self.threads,
            file,
            today,
            timetable,
            scratch: None,
            searched: None,
            shown_transfers: 0,
        });
        Ok(())
    }

    /// Searches as the server's stream does: `on_round` gets the rows ([`Scratch::rows`], a station by its number in
    /// the region) of the stations each round shows for the first time, or of all at once if the last search found
    /// them. Answers how many it showed in all.
    pub fn search(&mut self, options: Options, on_round: &mut dyn FnMut(&[u32])) -> Result<usize, String> {
        self.loaded()?.search(options, on_round)
    }

    /// The rides of the path the last search showed for the station, as JSON, for its journey from the server.
    pub fn rides(&mut self, station_id: &str) -> Result<String, String> {
        self.loaded()?.rides(station_id)
    }

    /// The loaded region's stations as JSON, in the order search rows number them.
    pub fn stations(&mut self) -> Result<String, String> {
        stations::json(&data_file::stations(&self.loaded()?.file)?)
    }

    /// The browser timetable file the engine searches, for the page to keep (#486); empty before a load.
    pub fn file(&self) -> &[u8] {
        self.loaded.as_ref().map_or(&[], |loaded| &loaded.file)
    }

    fn loaded(&mut self) -> Result<&mut Loaded, String> {
        self.loaded.as_mut().ok_or_else(|| "No timetable loaded".to_string())
    }
}

impl Loaded {
    fn search(&mut self, options: Options, on_round: &mut dyn FnMut(&[u32])) -> Result<usize, String> {
        self.shown_transfers = options.max_transfers;
        if self.searched.as_ref().is_some_and(|searched| options.is_part_of(searched)) {
            return Ok(self.show_known(on_round));
        }
        self.searched = None;
        let Some(start) = data_file::stations(&self.file)?.index_of(&options.start_id) else { return Ok(0) };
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
            Scratch::new(table, self.threads)
        });
        let mut rounds = Rounds::new(query);
        let mut total = 0;
        while let Some(found) = rounds.next(table, scratch) {
            total += found.len();
            if !found.is_empty() {
                on_round(&scratch.rows(table, &found));
            }
        }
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
        let table = build(&data_file::read(&self.file)?, self.today, mode, horizon)?;
        self.timetable = Some((mode, table));
        Ok(())
    }

    fn show_known(&self, on_round: &mut dyn FnMut(&[u32])) -> usize {
        let Some(((_, table), scratch)) = self.timetable.as_ref().zip(self.scratch.as_ref()) else { return 0 };
        let shown: Vec<u32> = (0..table.station_count)
            .filter(|&station| scratch.path(station, self.shown_transfers).is_some())
            .map(|station| station as u32).collect();
        if !shown.is_empty() {
            on_round(&scratch.rows(table, &shown));
        }
        shown.len()
    }

    fn rides(&self, station_id: &str) -> Result<String, String> {
        let searched = self.searched.as_ref().ok_or("No search ran")?;
        let ((_, table), scratch) = self.timetable.as_ref().zip(self.scratch.as_ref()).ok_or("No search ran")?;
        if station_id == searched.start_id {
            return Ok("[]".to_string());
        }
        let station = data_file::stations(&self.file)?.index_of(station_id);
        let path = station.and_then(|station| scratch.path(station, self.shown_transfers))
            .ok_or_else(|| format!("Not shown: {station_id}"))?;
        let mut rides: Vec<String> = scratch.rides_back(path).map(|(ride, left_at)| {
            let board = table.departures.place(ride.departure as usize);
            let alight = table.arrivals.place(left_at as usize);
            format!("{{\"trip\":{},\"boardEvent\":{},\"alightEvent\":{}}}", table.trip_id[trip_of(board)],
                    table.event(board), table.event(alight))
        }).collect();
        rides.reverse();
        Ok(format!("[{}]", rides.join(",")))
    }
}

/// The journey limit a request names in minutes: none for [`NO_JOURNEY_LIMIT`].
pub fn journey_limit(minutes: i32) -> Option<i32> {
    Some(minutes).filter(|&minutes| minutes != NO_JOURNEY_LIMIT)
}

/// Grows the memory by so much at once and gives it back to the allocator: in the browser every growth takes about a
/// millisecond, however small it is. Answers whether there was that much.
pub fn grow_memory(bytes: usize) -> bool {
    !cfg!(target_arch = "wasm32") || std::hint::black_box(&mut Vec::<u8>::new()).try_reserve_exact(bytes).is_ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn options_out_of_the_apis_bounds_are_refused() {
        let is_fine = |max_transfers, min_wait, max_wait, mode, horizon| {
            Options::parse("a", max_transfers, min_wait, max_wait, mode, horizon, NO_JOURNEY_LIMIT).is_ok()
        };
        assert!(!is_fine(11, 0, 180, "live", "4w"));
        assert!(!is_fine(2, 30, 20, "live", "4w"));
        assert!(!is_fine(2, 0, 361, "live", "4w"));
        assert!(!is_fine(2, 0, 180, "fast", "4w"));
        assert!(!is_fine(2, 0, 180, "network", "4w"));
        assert!(!is_fine(2, 0, 180, "live", "8w"));
        assert!(is_fine(10, 0, 360, "theoretical", "all"));
    }

    #[test]
    fn the_last_search_answers_only_for_fewer_changes() {
        let options = |max_transfers, max_wait, mode, horizon, max_journey| {
            Options::parse("a", max_transfers, 0, max_wait, mode, horizon, max_journey).unwrap()
        };
        let last = options(3, 180, "live", "4w", NO_JOURNEY_LIMIT);
        assert!(options(3, 180, "live", "4w", NO_JOURNEY_LIMIT).is_part_of(&last));
        assert!(options(1, 180, "live", "4w", NO_JOURNEY_LIMIT).is_part_of(&last));
        assert!(!options(4, 180, "live", "4w", NO_JOURNEY_LIMIT).is_part_of(&last));
        assert!(!options(3, 360, "live", "4w", NO_JOURNEY_LIMIT).is_part_of(&last));
        assert!(!options(3, 180, "theoretical", "4w", NO_JOURNEY_LIMIT).is_part_of(&last));
        assert!(!options(3, 180, "live", "all", NO_JOURNEY_LIMIT).is_part_of(&last));
        assert!(!options(3, 180, "live", "4w", 600).is_part_of(&last));
    }
}
