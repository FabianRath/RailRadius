//! The engine's native interface (#273), which the server calls through Java's FFM API (`NativeEngine`): the server
//! hands over its `TimetableStore`'s columns once per load, then runs searches on them round by round and copies each
//! result's columns into a `CompactResult`. Station, trip and event indices are the server's own.
//!
//! A function that fails answers null or a negative code, with its message in the calling thread's last error
//! ([`railradius_error`]). A panic is such a failure too: the native build unwinds (`scripts/engine.sh`), so it never
//! takes the JVM down, and the search's scratch is dropped instead of reused.

use std::any::Any;
use std::cell::RefCell;
use std::ffi::c_void;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use crate::days::{DayPatterns, Horizon, Mode};
use crate::search::{RoundSearch, Scratch};
use crate::store::{Parts, Store};

const NO_ROUND: i64 = -1;
const STOPPED: i64 = -2;
const FAILED: i64 = -3;
const NO_START: i32 = -1;
const NO_DEADLINE: i64 = i64::MAX;

// What railradius_result_column hands out, in Java's CompactResult.Labels order, then the chosen paths
const COLUMN_TRIP: i32 = 0;
const COLUMN_PREVIOUS: i32 = 1;
const COLUMN_DURATION_MINUTES: i32 = 2;
const COLUMN_BOARD_INDEX: i32 = 3;
const COLUMN_ALIGHT_INDEX: i32 = 4;
const COLUMN_TRANSFERS: i32 = 5;
const COLUMN_CHOSEN_START: i32 = 6;
const COLUMN_CHOSEN_LABELS: i32 = 7;

thread_local! {
    static LAST_ERROR: RefCell<String> = const { RefCell::new(String::new()) };
}

/// One load's store, and the scratches of the searches that ran on it, one per search running at once.
pub struct ServerStore {
    store: Arc<Store>,
    idle: Mutex<Vec<Scratch>>,
    // Per horizon, the trips' day masks as of the day they were last worked out for
    masks: Mutex<[Option<(i32, Arc<[u64]>)>; 2]>,
    // How many a search on the store may use
    threads: usize,
}

impl ServerStore {
    fn masks(&self, horizon: Horizon, today: i32) -> Arc<[u64]> {
        let mut masks = self.masks.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        let known = &mut masks[horizon as usize];
        if let Some((_, masks)) = known.as_ref().filter(|(day, _)| *day == today) {
            return Arc::clone(masks);
        }
        let worked_out: Arc<[u64]> = self.store.day_patterns.horizon_masks(horizon, today).into();
        *known = Some((today, Arc::clone(&worked_out)));
        worked_out
    }

    fn scratch(&self) -> Scratch {
        let idle = self.idle.lock().unwrap_or_else(|poisoned| poisoned.into_inner()).pop();
        idle.unwrap_or_else(|| Scratch::new(&self.store))
    }
}

/// A search and its latest round's paths and result, which Java reads from its memory.
pub struct ServerSearch {
    owner: Arc<ServerStore>,
    search: Option<RoundSearch>,
    // Per path the round added: station, transfers, minutes, 1 if estimated
    round_paths: Vec<i32>,
    result: Option<ResultColumns>,
}

struct ResultColumns {
    trip: Vec<i32>,
    previous: Vec<i32>,
    duration_minutes: Vec<i32>,
    board_idx: Vec<i16>,
    alight_idx: Vec<i16>,
    transfers: Vec<u8>,
    chosen_start: Vec<i32>,
    chosen_labels: Vec<i32>,
    max_transfers: i32,
}

/// Copies the server's store columns ([`railradius_store_build`] then derives the store from them): `trip_first_event`
/// has one entry more than there are trips, the event columns one per event, `pattern_word_start` one more than
/// there are day patterns. It only copies, so Java may hand it heap arrays without letting the GC run meanwhile.
///
/// # Safety
/// Each pointer points to as many values as its length says, and stays valid during the call.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn railradius_store_columns(
    station_count: i64,
    trip_first_event: *const i32, trip_bound_count: i64,
    ev_station: *const i32, ev_dep_sec: *const i32, ev_arr_sec: *const i32, event_count: i64,
    no_boarding: *const u64, no_alighting: *const u64, access_len: i64,
    trip_day_pattern: *const i32, trip_quality: *const u8,
    regular_departure: *const u64, regular_departure_len: i64,
    pattern_first_word: *const i32, pattern_word_start: *const i32, pattern_count: i64,
    pattern_words: *const u64, pattern_words_len: i64,
    every_day_patterns: *const i32, every_day_len: i64,
) -> *mut Parts {
    let copied_parts = guarded(|| {
        let trip_count = trip_bound_count - 1;
        // SAFETY: the caller's contract
        Ok(unsafe {
            Parts {
                station_count: station_count as usize,
                trip_first_event: copied(trip_first_event, trip_bound_count),
                ev_station: copied(ev_station, event_count),
                ev_dep_sec: copied(ev_dep_sec, event_count),
                ev_arr_sec: copied(ev_arr_sec, event_count),
                no_boarding: copied(no_boarding, access_len),
                no_alighting: copied(no_alighting, access_len),
                day_patterns: DayPatterns::from_columns(slice(pattern_first_word, pattern_count),
                                                        slice(pattern_word_start, pattern_count + 1),
                                                        slice(pattern_words, pattern_words_len),
                                                        slice(every_day_patterns, every_day_len)),
                trip_day_pattern: copied(trip_day_pattern, trip_count),
                trip_quality: copied(trip_quality, trip_count),
                regular_departure: copied(regular_departure, regular_departure_len),
            }
        })
    });
    copied_parts.map_or(std::ptr::null_mut(), |parts| Box::into_raw(Box::new(parts)))
}

/// The store of the columns, which it takes, each search on it spread over up to `threads` threads; null if they
/// don't make one.
///
/// # Safety
/// `parts` came from [`railradius_store_columns`] and is passed here once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_store_build(parts: *mut Parts, threads: i32) -> *const ServerStore {
    // SAFETY: the caller's contract
    let parts = unsafe { Box::from_raw(parts) };
    let built = guarded(|| {
        Ok(ServerStore {
            store: Arc::new(Store::new(*parts)?),
            idle: Mutex::new(Vec::new()),
            masks: Mutex::new([None, None]),
            threads: usize::try_from(threads).map_err(|_| "Negative threads".to_string())?,
        })
    });
    built.map_or(std::ptr::null(), |store| Arc::into_raw(Arc::new(store)))
}

/// Lets go of the store; searches still running on it keep it until they are closed.
///
/// # Safety
/// `store` came from [`railradius_store_new`] and is freed once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_store_free(store: *const ServerStore) {
    // SAFETY: the caller's contract
    drop(unsafe { Arc::from_raw(store) });
}

/// Starts a search from the station index ([`NO_START`] for a start the store doesn't know: it finds nothing), in
/// the mode and over the horizon as a request names them, today an epoch day. It stops once `deadline_nanos` from
/// now have passed (`i64::MAX`: never). Null if it can't start.
///
/// # Safety
/// `store` is live; the texts are UTF-8 of their lengths.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn railradius_search_start(
    store: *const ServerStore, start: i32, max_transfers: i32, min_wait_minutes: i32, max_wait_minutes: i32,
    mode: *const u8, mode_len: i64, horizon: *const u8, horizon_len: i64, today: i32, deadline_nanos: i64,
) -> *mut ServerSearch {
    let started = guarded(|| {
        // SAFETY: the caller's contract; the Arc the store's pointer holds stays with the caller
        let owner = unsafe {
            Arc::increment_strong_count(store);
            Arc::from_raw(store)
        };
        // SAFETY: the caller's contract
        let (mode, horizon) = unsafe { (text(mode, mode_len), text(horizon, horizon_len)) };
        let (mode, horizon) = (Mode::parse(&mode)?, Horizon::parse(&horizon)?);
        let start = if start == NO_START { None } else { Some(start as usize) };
        let max_transfers = usize::try_from(max_transfers).map_err(|_| "Negative transfers".to_string())?;
        let mut search = RoundSearch::start(Arc::clone(&owner.store), owner.masks(horizon, today), owner.scratch(),
                                            start, max_transfers, min_wait_minutes, max_wait_minutes, mode, horizon,
                                            today)?;
        search.use_threads(owner.threads);
        if deadline_nanos != NO_DEADLINE {
            let deadline = Instant::now().checked_add(Duration::from_nanos(deadline_nanos.max(0) as u64));
            if let Some(deadline) = deadline {
                search.stop_after(deadline);
            }
        }
        Ok(ServerSearch { owner, search: Some(search), round_paths: Vec::new(), result: None })
    });
    started.map_or(std::ptr::null_mut(), |search| Box::into_raw(Box::new(search)))
}

/// Runs the next round: how many paths it added, which [`railradius_search_round_paths`] then holds; [`NO_ROUND`] if
/// none was left, [`STOPPED`] if the search ran past its deadline.
///
/// # Safety
/// `search` is live and used by one thread at a time.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_search_next_round(search: *mut ServerSearch) -> i64 {
    // SAFETY: the caller's contract
    let search = unsafe { &mut *search };
    let ran = guarded(|| {
        let running = search.search.as_mut().ok_or("The search failed")?;
        search.round_paths.clear();
        let round_paths = &mut search.round_paths;
        let ran = running.next_round(|paths| {
            for (station, path) in paths {
                round_paths.extend([station as i32, path.transfers, path.duration_minutes, i32::from(path.estimated)]);
            }
        });
        Ok(if ran {
            (search.round_paths.len() / 4) as i64
        } else if running.stopped() {
            STOPPED
        } else {
            NO_ROUND
        })
    });
    ran.unwrap_or_else(|()| {
        search.search = None;
        FAILED
    })
}

/// The paths of the last round, four values each: station, transfers, minutes, 1 if one of its trains has
/// estimated days.
///
/// # Safety
/// `search` is live; the values last until its next call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_search_round_paths(search: *const ServerSearch) -> *const i32 {
    // SAFETY: the caller's contract
    unsafe { (*search).round_paths.as_ptr() }
}

/// Works out the result of the rounds so far, whose columns [`railradius_result_column`] then hands out: 0, or
/// [`FAILED`].
///
/// # Safety
/// `search` is live and used by one thread at a time.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_search_result(search: *mut ServerSearch) -> i64 {
    // SAFETY: the caller's contract
    let search = unsafe { &mut *search };
    let worked_out = guarded(|| {
        let result = search.search.as_mut().ok_or("The search failed")?.result();
        let (labels, chosen, max_transfers) = result.parts();
        Ok(ResultColumns {
            trip: labels.trip.clone(),
            previous: labels.previous.clone(),
            duration_minutes: labels.duration_minutes.iter().map(|&minutes| i32::from(minutes)).collect(),
            board_idx: labels.board_idx.clone(),
            alight_idx: labels.alight_idx.clone(),
            transfers: labels.transfers.clone(),
            chosen_start: chosen.start.iter().map(|&start| start as i32).collect(),
            chosen_labels: chosen.labels.clone(),
            max_transfers,
        })
    });
    match worked_out {
        Ok(columns) => {
            search.result = Some(columns);
            0
        }
        Err(()) => {
            search.search = None;
            FAILED
        }
    }
}

/// One column of the result ([`COLUMN_TRIP`] and on) and its length; null for an unknown column or before
/// [`railradius_search_result`].
///
/// # Safety
/// `search` is live; `len` points to an i64. The values last until the search's next call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_result_column(search: *const ServerSearch, column: i32, len: *mut i64)
                                                  -> *const c_void {
    // SAFETY: the caller's contract
    let Some(result) = (unsafe { &(*search).result }) else { return std::ptr::null() };
    let (ptr, count): (*const c_void, usize) = match column {
        COLUMN_TRIP => (result.trip.as_ptr().cast(), result.trip.len()),
        COLUMN_PREVIOUS => (result.previous.as_ptr().cast(), result.previous.len()),
        COLUMN_DURATION_MINUTES => (result.duration_minutes.as_ptr().cast(), result.duration_minutes.len()),
        COLUMN_BOARD_INDEX => (result.board_idx.as_ptr().cast(), result.board_idx.len()),
        COLUMN_ALIGHT_INDEX => (result.alight_idx.as_ptr().cast(), result.alight_idx.len()),
        COLUMN_TRANSFERS => (result.transfers.as_ptr().cast(), result.transfers.len()),
        COLUMN_CHOSEN_START => (result.chosen_start.as_ptr().cast(), result.chosen_start.len()),
        COLUMN_CHOSEN_LABELS => (result.chosen_labels.as_ptr().cast(), result.chosen_labels.len()),
        _ => return std::ptr::null(),
    };
    // SAFETY: the caller's contract
    unsafe { *len = count as i64 };
    ptr
}

/// The most transfers a path of the result may have: fewer than the search's while it has rounds left.
///
/// # Safety
/// `search` is live, after [`railradius_search_result`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_result_max_transfers(search: *const ServerSearch) -> i32 {
    // SAFETY: the caller's contract
    unsafe { (*search).result.as_ref().map_or(-1, |result| result.max_transfers) }
}

/// Ends the search; its scratch goes to the next search on the store, unless the search failed.
///
/// # Safety
/// `search` came from [`railradius_search_start`] and is closed once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_search_close(search: *mut ServerSearch) {
    // SAFETY: the caller's contract
    let search = unsafe { Box::from_raw(search) };
    if let Some(running) = search.search {
        search.owner.idle.lock().unwrap_or_else(|poisoned| poisoned.into_inner()).push(running.into_scratch());
    }
}

/// The calling thread's last error message, UTF-8, its length in `len`.
///
/// # Safety
/// `len` points to an i64. The text lasts until the thread's next call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_error(len: *mut i64) -> *const u8 {
    LAST_ERROR.with_borrow(|error| {
        // SAFETY: the caller's contract
        unsafe { *len = error.len() as i64 };
        error.as_ptr()
    })
}

/// The value; or, on an error or a panic, the message kept as the thread's last error.
fn guarded<T>(work: impl FnOnce() -> Result<T, String>) -> Result<T, ()> {
    let message = match catch_unwind(AssertUnwindSafe(work)) {
        Ok(Ok(value)) => return Ok(value),
        Ok(Err(message)) => message,
        Err(panic) => format!("The engine panicked: {}", panic_message(&*panic)),
    };
    LAST_ERROR.with_borrow_mut(|error| *error = message);
    Err(())
}

fn panic_message(panic: &dyn Any) -> &str {
    panic.downcast_ref::<&str>().copied().or_else(|| panic.downcast_ref::<String>().map(String::as_str)).unwrap_or("")
}

/// # Safety
/// `ptr` points to `len` values (any pointer when `len` is 0).
unsafe fn slice<'a, T>(ptr: *const T, len: i64) -> &'a [T] {
    if len <= 0 {
        return &[];
    }
    // SAFETY: the caller's contract
    unsafe { std::slice::from_raw_parts(ptr, len as usize) }
}

/// # Safety
/// As [`slice`].
unsafe fn copied<T: Clone>(ptr: *const T, len: i64) -> Vec<T> {
    // SAFETY: the caller's contract
    unsafe { slice(ptr, len) }.to_vec()
}

/// # Safety
/// As [`slice`].
unsafe fn text(ptr: *const u8, len: i64) -> String {
    // SAFETY: the caller's contract
    String::from_utf8_lossy(unsafe { slice(ptr, len) }).into_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A store of one trip from station 0 at 08:00 to station 1 at 08:20, every day.
    fn one_trip_store() -> *const ServerStore {
        let (trip_first_event, ev_station, ev_dep_sec, ev_arr_sec) = ([0, 2], [0, 1], [28_800, -1], [-1, 30_000]);
        let (trip_day_pattern, trip_quality, regular_departure) = ([0], [0u8], [0b11u64]);
        let (no_boarding, no_alighting) = ([0u64], [0u64]);
        let (first_words, word_start, every_day) = ([0], [0, 0], [0]);
        // SAFETY: each pointer has the length passed with it
        unsafe {
            let parts = railradius_store_columns(2, trip_first_event.as_ptr(), 2, ev_station.as_ptr(),
                                                 ev_dep_sec.as_ptr(), ev_arr_sec.as_ptr(), 2,
                                                 no_boarding.as_ptr(), no_alighting.as_ptr(), 1,
                                                 trip_day_pattern.as_ptr(), trip_quality.as_ptr(),
                                                 regular_departure.as_ptr(), 1, first_words.as_ptr(),
                                                 word_start.as_ptr(), 1, [0u64; 0].as_ptr(), 0, every_day.as_ptr(), 1);
            railradius_store_build(parts, 2)
        }
    }

    fn start(store: *const ServerStore, deadline_nanos: i64) -> *mut ServerSearch {
        // SAFETY: the store is live, the texts have their lengths
        unsafe { railradius_search_start(store, 0, 2, 0, 180, b"live".as_ptr(), 4, b"4w".as_ptr(), 2, 20_000,
                                         deadline_nanos) }
    }

    #[test]
    fn a_search_hands_out_its_rounds_and_its_result_as_columns() {
        let store = one_trip_store();
        let search = start(store, NO_DEADLINE);
        // SAFETY: store and search are live until freed at the end
        unsafe {
            railradius_store_free(store);
            assert_eq!(railradius_search_next_round(search), 1);
            assert_eq!(std::slice::from_raw_parts(railradius_search_round_paths(search), 4), [1, 0, 20, 0]);
            // Round 1 boards nothing at station 1, so no round follows it
            assert_eq!(railradius_search_next_round(search), 0);
            assert_eq!(railradius_search_next_round(search), NO_ROUND);
            assert_eq!(railradius_search_result(search), 0);
            let mut len = 0;
            let trips = railradius_result_column(search, COLUMN_TRIP, &mut len).cast::<i32>();
            assert_eq!(std::slice::from_raw_parts(trips, len as usize), [0]);
            let chosen = railradius_result_column(search, COLUMN_CHOSEN_START, &mut len).cast::<i32>();
            assert_eq!(std::slice::from_raw_parts(chosen, len as usize), [0, 0, 1]);
            assert_eq!(railradius_result_max_transfers(search), 2);
            railradius_search_close(search);
        }
    }

    #[test]
    fn a_search_past_its_deadline_stops_before_its_next_round_and_runs_none_after() {
        let store = one_trip_store();
        let search = start(store, 0);
        // SAFETY: store and search are live until freed at the end
        unsafe {
            assert_eq!(railradius_search_next_round(search), 1);
            assert_eq!(railradius_search_next_round(search), STOPPED);
            assert!(!(*search).search.as_ref().unwrap().has_next_round());
            railradius_search_close(search);
            let again = start(store, NO_DEADLINE);
            assert_eq!(railradius_search_next_round(again), 1);
            railradius_search_close(again);
            railradius_store_free(store);
        }
    }

    #[test]
    fn an_error_is_kept_for_the_thread() {
        assert!(guarded::<()>(|| Err("No such mode".to_string())).is_err());
        let mut len = 0;
        // SAFETY: len is an i64
        let ptr = unsafe { railradius_error(&mut len) };
        // SAFETY: the error lives until this thread's next call
        assert_eq!(unsafe { text(ptr, len) }, "No such mode");
    }

    #[test]
    fn a_panic_is_an_error_with_its_message() {
        assert!(guarded::<()>(|| panic!("out of bounds")).is_err());
        LAST_ERROR.with_borrow(|error| assert_eq!(error, "The engine panicked: out of bounds"));
    }
}
