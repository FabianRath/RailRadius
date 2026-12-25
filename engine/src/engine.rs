//! The browser engine (#7, #12): the server's search on the browser's timetable file of one region (#258), and the
//! last search's result for its stations' rides (Java's `BrowserEngine`, `ShownStations`, `BrowserJson`).
//!
//! Searches run up to [`MAX_TRANSFERS`], round by round (#187): a search answers once it has the rounds asked for,
//! and [`Engine::continue_search`] runs the others while the page waits. A search that differs only in its transfer
//! count then goes on from there, or is cut from the finished result.

use std::collections::{HashMap, HashSet};
use std::fmt::Write;
use std::sync::Arc;

use crate::data_file::{self, Station};
use crate::days::{Horizon, Mode};
use crate::search::{MAX_TRANSFERS, PathSummary, RoundSearch, Scratch, SearchResult};
use crate::store::Store;
use crate::time::{format_duration, parse_date};

// The longest wait at a change the API allows
const MAX_TRANSFER_WAIT_MINUTES: i32 = 360;

/// What a search is: where it starts, how long it may wait at each change, which trips it rides and how far ahead it
/// looks, at a transfer count.
#[derive(Clone, PartialEq)]
struct Options {
    start_id: String,
    max_transfers: usize,
    min_wait_minutes: i32,
    max_wait_minutes: i32,
    mode: Mode,
    horizon: Horizon,
}

impl Options {
    fn with_max_transfers(&self, max_transfers: usize) -> Options {
        Options { max_transfers, ..self.clone() }
    }
}

/// One region's timetable and what the engine keeps between requests.
pub struct Loaded {
    pub store: Arc<Store>,
    pub stations: Vec<Station>,
    index: HashMap<String, usize>,
    pub today: i32,
    masks: [Option<Arc<[u64]>>; 2],
    idle: Option<Scratch>,
    // The last search's result and journey limit, for its stations' rides
    last: Option<(SearchResult, String, i32)>,
    // The search the rounds belong to, at the transfer count it runs up to
    searched: Option<Options>,
    // While it has rounds left; then its result in finished
    running: Option<RoundSearch>,
    finished: Option<SearchResult>,
}

#[derive(Default)]
pub struct Engine {
    loaded: Option<Loaded>,
}

impl Engine {
    /// Loads an unzipped browser timetable file in place of the one loaded before, which it drops first, so two
    /// regions are never in memory at once; today (yyyy-mm-dd) says which days are past.
    pub fn load(&mut self, file: &[u8], today: &str) -> Result<(), String> {
        self.loaded = None;
        let today = parse_date(today)?;
        let data = data_file::read(file)?;
        let index = data.stations.iter().enumerate().rev().map(|(i, station)| (station.id.clone(), i)).collect();
        self.loaded = Some(Loaded {
            store: Arc::new(data.store),
            stations: data.stations,
            index,
            today,
            masks: [None, None],
            idle: None,
            last: None,
            searched: None,
            running: None,
            finished: None,
        });
        Ok(())
    }

    pub fn loaded(&mut self) -> Result<&mut Loaded, String> {
        self.loaded.as_mut().ok_or_else(|| "No timetable loaded".to_string())
    }

    /// [`Self::search_found`] with each round's stations as JSON in the stream's shape.
    #[allow(clippy::too_many_arguments)]
    pub fn search(&mut self, start_id: &str, max_transfers: i32, min_wait_minutes: i32, max_wait_minutes: i32,
                  mode: &str, horizon: &str, max_journey_minutes: i32, on_round: &mut dyn FnMut(&str))
                  -> Result<usize, String> {
        self.search_found(start_id, max_transfers, min_wait_minutes, max_wait_minutes, mode, horizon,
                          max_journey_minutes, &mut |stations, found| on_round(&summaries(stations, found)))
    }

    /// Searches as the server's stream does: after each round, `on_round` gets the region's stations and those the
    /// round shows for the first time. Answers how many stations it showed in all.
    #[allow(clippy::too_many_arguments)]
    pub fn search_found(&mut self, start_id: &str, max_transfers: i32, min_wait_minutes: i32, max_wait_minutes: i32,
                        mode: &str, horizon: &str, max_journey_minutes: i32,
                        on_round: &mut dyn FnMut(&[Station], &[Found])) -> Result<usize, String> {
        let loaded = self.loaded()?;
        let options = options(start_id, max_transfers, min_wait_minutes, max_wait_minutes, mode, horizon)?;
        let max_transfers = options.max_transfers;
        let mut shown = Shown::new(loaded.index.get(start_id).copied(), max_journey_minutes);
        loaded.last = None;
        if loaded.searched.as_ref().is_none_or(|searched| searched.with_max_transfers(max_transfers) != options) {
            loaded.start(options)?;
        }
        let mut result = loaded.finished.clone();
        if let Some(running) = loaded.running.as_mut() {
            let stations = &loaded.stations;
            // The rounds that ran already show at once
            if running.finished_rounds() > 0 {
                let ran = running.result().with_max_transfers(max_transfers as i32);
                send(on_round, stations, shown.new_in_result(&ran));
            }
            while running.finished_rounds() <= max_transfers
                && running.next_round(|paths| send(on_round, stations, shown.new_in_round(&paths)))
            {}
            let ran = running.result();
            let done = !running.has_next_round();
            result = Some(ran.clone());
            if done {
                loaded.finish(ran);
            }
        }
        let result = result.expect("a search either runs or has finished").with_max_transfers(max_transfers as i32);
        send(on_round, &loaded.stations, shown.new_in_result(&result));
        loaded.last = Some((result, start_id.to_string(), max_journey_minutes));
        Ok(shown.count())
    }

    /// Runs the next round of the last search, which no search shows: true while it has rounds left.
    pub fn continue_search(&mut self) -> bool {
        let Some(loaded) = self.loaded.as_mut() else { return false };
        let Some(running) = loaded.running.as_mut() else { return false };
        running.next_round(|_| {});
        if running.has_next_round() {
            return true;
        }
        let result = running.result();
        loaded.finish(result);
        false
    }

    /// The rides of the path the last search showed for the station, as JSON, for its journey from the server.
    pub fn rides(&mut self, station_id: &str) -> Result<String, String> {
        let loaded = self.loaded()?;
        let (result, start_id, max_journey_minutes) = loaded.last.as_ref().ok_or("No search ran")?;
        let station = loaded.index.get(station_id).copied();
        let paths = if station_id == start_id {
            vec![crate::search::START_PATH]
        } else {
            station.map(|station| result.paths_of(station)).unwrap_or_default()
        };
        let path = fewest_transfers_within(&paths, *max_journey_minutes)
            .ok_or_else(|| format!("Not shown: {station_id}"))?;
        let station = if station_id == start_id { None } else { station };
        let mut json = String::from("[");
        for ride in result.rides(station, path.transfers)? {
            if json.len() > 1 {
                json.push(',');
            }
            let _ = write!(json, "{{\"trip\":{},\"boardEvent\":{},\"alightEvent\":{}}}", ride.trip, ride.board_event,
                           ride.alight_event);
        }
        json.push(']');
        Ok(json)
    }

    /// The loaded region's stations as JSON, in the order [`Found`] numbers them, each as a search's summaries begin.
    pub fn stations(&mut self) -> Result<String, String> {
        let loaded = self.loaded()?;
        let mut json = String::from("[");
        for station in &loaded.stations {
            if json.len() > 1 {
                json.push(',');
            }
            identity(&mut json, station);
            json.push('}');
        }
        json.push(']');
        Ok(json)
    }
}

impl Loaded {
    /// The station's index, if the region has it.
    pub fn index_of(&self, station_id: &str) -> Option<usize> {
        self.index.get(station_id).copied()
    }

    /// The trips' day masks of the horizon as of today, worked out once per load.
    pub fn masks(&mut self, horizon: Horizon) -> Arc<[u64]> {
        let (store, today) = (&self.store, self.today);
        Arc::clone(self.masks[horizon as usize]
            .get_or_insert_with(|| store.day_patterns.horizon_masks(horizon, today).into()))
    }

    /// A search from scratch up to the given transfers; the scratch goes back with [`Self::give_back`].
    #[allow(clippy::too_many_arguments)]
    pub fn start_search(&mut self, start_id: &str, max_transfers: usize, min_wait_minutes: i32,
                        max_wait_minutes: i32, mode: Mode, horizon: Horizon) -> Result<RoundSearch, String> {
        let masks = self.masks(horizon);
        let scratch = self.idle.take().unwrap_or_else(|| Scratch::new(&self.store));
        RoundSearch::start(Arc::clone(&self.store), masks, scratch, self.index_of(start_id), max_transfers,
                           min_wait_minutes, max_wait_minutes, mode, horizon, self.today)
    }

    pub fn give_back(&mut self, search: RoundSearch) {
        self.idle = Some(search.into_scratch());
    }

    fn start(&mut self, options: Options) -> Result<(), String> {
        if let Some(running) = self.running.take() {
            self.give_back(running);
        }
        self.finished = None;
        self.searched = None;
        self.running = Some(self.start_search(&options.start_id, MAX_TRANSFERS, options.min_wait_minutes,
                                              options.max_wait_minutes, options.mode, options.horizon)?);
        self.searched = Some(options.with_max_transfers(MAX_TRANSFERS));
        Ok(())
    }

    fn finish(&mut self, result: SearchResult) {
        self.finished = Some(result);
        if let Some(running) = self.running.take() {
            self.give_back(running);
        }
    }
}

/// The options of a search as a request names them.
fn options(start_id: &str, max_transfers: i32, min_wait_minutes: i32, max_wait_minutes: i32, mode: &str,
           horizon: &str) -> Result<Options, String> {
    let mode = Mode::parse(mode)?;
    let horizon = Horizon::parse(horizon)?;
    if !(0..=MAX_TRANSFERS as i32).contains(&max_transfers) {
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
    })
}

/// The first path within the journey limit: paths go by ascending transfers, so a station whose fewest-transfer
/// path is too long still shows with a faster one with more transfers (B4).
fn fewest_transfers_within(paths: &[PathSummary], max_journey_minutes: i32) -> Option<PathSummary> {
    paths.iter().copied().find(|path| path.duration_minutes <= max_journey_minutes)
}

/// A station a search shows, by its number in the region, and the path it shows.
pub type Found = (usize, PathSummary);

/// The stations a search shows as its rounds end: each once, with its first path within the max journey time, never
/// the start station. The server's stream picks them the same way.
struct Shown {
    start: Option<usize>,
    max_journey_minutes: i32,
    shown: HashSet<usize>,
}

impl Shown {
    fn new(start: Option<usize>, max_journey_minutes: i32) -> Shown {
        Shown { start, max_journey_minutes, shown: HashSet::new() }
    }

    fn count(&self) -> usize {
        self.shown.len()
    }

    fn new_in_round(&mut self, round_paths: &[(usize, PathSummary)]) -> Vec<Found> {
        let mut found = Vec::new();
        for &(station, path) in round_paths {
            self.add_if_new(&mut found, station, &[path]);
        }
        found
    }

    fn new_in_result(&mut self, result: &SearchResult) -> Vec<Found> {
        let mut found = Vec::new();
        result.for_each_station(|station, paths| {
            if let Some(station) = station {
                self.add_if_new(&mut found, station, &paths);
            }
        });
        found
    }

    fn add_if_new(&mut self, found: &mut Vec<Found>, station: usize, paths: &[PathSummary]) {
        if Some(station) == self.start || self.shown.contains(&station) {
            return;
        }
        let Some(path) = fewest_transfers_within(paths, self.max_journey_minutes) else { return };
        found.push((station, path));
        self.shown.insert(station);
    }
}

fn summaries(stations: &[Station], found: &[Found]) -> String {
    let mut json = String::from("[");
    for &(station, path) in found {
        if json.len() > 1 {
            json.push(',');
        }
        summary(&mut json, &stations[station], path);
    }
    json.push(']');
    json
}

/// A station as the stream's `ReachableStationSummary`.
fn summary(json: &mut String, station: &Station, path: PathSummary) {
    identity(json, station);
    let _ = write!(json, ",\"transfers\":{},\"totalDuration\":", path.transfers);
    text(json, Some(&format_duration(path.duration_minutes)));
    let _ = write!(json, ",\"totalDurationMinutes\":{}", path.duration_minutes);
    // Left out unless true, as the server's stream does
    if path.estimated {
        json.push_str(",\"estimatedOnly\":true");
    }
    json.push('}');
}

/// What a summary says of the station whatever the search, without the closing brace.
fn identity(json: &mut String, station: &Station) {
    json.push_str("{\"stopId\":");
    text(json, Some(&station.id));
    json.push_str(",\"stopName\":");
    text(json, station.name.as_deref());
    json.push_str(",\"country\":");
    text(json, station.country.as_deref());
    json.push_str(",\"latitude\":");
    number(json, station.latitude);
    json.push_str(",\"longitude\":");
    number(json, station.longitude);
}

fn send(on_round: &mut dyn FnMut(&[Station], &[Found]), stations: &[Station], found: Vec<Found>) {
    if !found.is_empty() {
        on_round(stations, &found);
    }
}

fn number(json: &mut String, value: Option<f64>) {
    match value {
        Some(value) => {
            let _ = write!(json, "{value}");
        }
        None => json.push_str("null"),
    }
}

fn text(json: &mut String, value: Option<&str>) {
    let Some(value) = value else {
        json.push_str("null");
        return;
    };
    json.push('"');
    for c in value.chars() {
        match c {
            '"' | '\\' => {
                json.push('\\');
                json.push(c);
            }
            c if (c as u32) < 0x20 => {
                let _ = write!(json, "\\u{:04x}", c as u32);
            }
            c => json.push(c),
        }
    }
    json.push('"');
}

#[cfg(test)]
mod tests {
    use super::*;

    fn station(id: &str, name: Option<&str>, latitude: Option<f64>) -> Station {
        Station {
            id: id.to_string(),
            name: name.map(str::to_string),
            country: name.map(|_| "AT".to_string()),
            latitude,
            longitude: latitude.map(|_| 16.0),
        }
    }

    #[test]
    fn summaries_are_the_streams_json_with_text_escaped() {
        let mut json = String::new();
        let path = PathSummary { transfers: 2, duration_minutes: 65, estimated: true };
        summary(&mut json, &station("austria:1", Some("Wien \"Hbf\"\\\u{1}"), Some(48.18518412345)), path);
        assert_eq!(json, "{\"stopId\":\"austria:1\",\"stopName\":\"Wien \\\"Hbf\\\"\\\\\\u0001\",\"country\":\"AT\",\
                          \"latitude\":48.18518412345,\"longitude\":16,\"transfers\":2,\"totalDuration\":\"1h 5m\",\
                          \"totalDurationMinutes\":65,\"estimatedOnly\":true}");
    }

    #[test]
    fn a_station_without_name_or_coordinates_has_nulls() {
        let mut json = String::new();
        let path = PathSummary { transfers: 0, duration_minutes: 5, estimated: false };
        summary(&mut json, &station("x:2", None, None), path);
        assert_eq!(json, "{\"stopId\":\"x:2\",\"stopName\":null,\"country\":null,\"latitude\":null,\"longitude\":null,\
                          \"transfers\":0,\"totalDuration\":\"5m\",\"totalDurationMinutes\":5}");
    }

    #[test]
    fn options_out_of_the_apis_bounds_are_refused() {
        assert!(options("a", 6, 0, 180, "live", "4w").is_err());
        assert!(options("a", 2, 30, 20, "live", "4w").is_err());
        assert!(options("a", 2, 0, 361, "live", "4w").is_err());
        assert!(options("a", 2, 0, 180, "fast", "4w").is_err());
        assert!(options("a", 2, 0, 180, "live", "8w").is_err());
        assert!(options("a", 5, 0, 360, "theoretical", "all").is_ok());
    }
}
