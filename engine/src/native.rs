//! The engine's native interface (#273), which the server calls through Java's FFM API (`NativeEngine`): the server
//! hands over its `TimetableStore`'s columns for the timetable of a mode, a horizon and a day, then runs searches on it
//! round by round and copies each result's columns into a `CompactResult`. Station, trip and event indices are the
//! server's own.
//!
//! A function that fails answers null or a negative code, with its message in the calling thread's last error
//! ([`railradius_error`]). A panic is such a failure too: the native build unwinds (`scripts/engine.sh`), so it never
//! takes the JVM down, and the search's scratch is dropped instead of reused.

use std::any::Any;
use std::cell::RefCell;
use std::ffi::c_void;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use crate::days::{Horizon, Mode, day_patterns};
use crate::engine::journey_limit;
use crate::result::{NO_LABEL, ResultColumns};
use crate::search::build::build;
use crate::search::columns::{Columns, ColumnsSource};
use crate::search::search::{Query, Rounds, Scratch};
use crate::search::timetable::Timetable;

const NO_ROUND: i64 = -1;
const STOPPED: i64 = -2;
const FAILED: i64 = -3;
const NO_START: i32 = -1;
const NO_DEADLINE: i64 = i64::MAX;

// What railradius_result_column hands out, in Java's CompactResult.Labels order, then each station's label
const COLUMN_TRIP: i32 = 0;
const COLUMN_PREVIOUS: i32 = 1;
const COLUMN_DURATION_MINUTES: i32 = 2;
const COLUMN_BOARD_INDEX: i32 = 3;
const COLUMN_ALIGHT_INDEX: i32 = 4;
const COLUMN_TRANSFERS: i32 = 5;
const COLUMN_LABEL_OF: i32 = 6;
// Per station how often it is reached, packed (`ResultColumns::frequency`)
const COLUMN_FREQUENCY: i32 = 7;

thread_local! {
    static LAST_ERROR: RefCell<String> = const { RefCell::new(String::new()) };
}

/// The process's scratches, whatever timetables they were made for: there are never more than the caller of
/// [`railradius_search_start`] says to keep, or than searches run at once if that is more.
static SCRATCHES: Mutex<Scratches> = Mutex::new(Scratches { idle: Vec::new(), lent: 0 });
static SERIALS: AtomicU64 = AtomicU64::new(0);

struct Scratches {
    // Those no search runs on, oldest first, each with the serial of the timetable it was made for
    idle: Vec<(u64, Scratch)>,
    // Searches that took one and are not closed yet
    lent: usize,
}

/// A timetable, whose idle scratches ([`SCRATCHES`]) go with it.
pub struct ServerTimetable {
    table: Timetable,
    serial: u64,
    // How many a search on it may use
    threads: usize,
}

impl Drop for ServerTimetable {
    fn drop(&mut self) {
        let mut scratches = scratches();
        let (own, others): (Vec<_>, Vec<_>) = std::mem::take(&mut scratches.idle).into_iter()
            .partition(|&(serial, _)| serial == self.serial);
        scratches.idle = others;
        // Dropping a scratch joins its threads, which no other search should wait for
        drop(scratches);
        drop(own);
    }
}

/// A search and its latest round's paths and result, which Java reads from its memory.
pub struct ServerSearch {
    owner: Arc<ServerTimetable>,
    // Whether it counts in `Scratches::lent`: it has a start
    lent: bool,
    // None without a start or once the search failed
    running: Option<(Rounds, Scratch)>,
    deadline: Option<Instant>,
    // The rows (`Scratch::rows`) of the round's paths
    round_paths: Vec<u32>,
    result: ResultColumns,
}

/// Copies the server's store columns ([`railradius_timetable_build`] then builds from them): `trip_first_event` has one
/// entry more than there are trips, the event columns one per event, `pattern_word_start` one more than there are day
/// patterns, the change and check-in minutes one per station, the feeds' columns one per run of a feed's trips,
/// `city_start` one more than there are cities. It only copies, so Java may hand it heap arrays without letting the GC
/// run meanwhile.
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
    change_minutes: *const u8, check_in_minutes: *const u8, check_in: *const u64, check_in_len: i64,
    feed_first_trip: *const i32, feed_last_day: *const i32, feed_len: i64,
    city_start: *const i32, city_start_len: i64, city_stations: *const i32, city_stations_len: i64,
) -> *mut Columns {
    let copied_columns = guarded(|| {
        let trip_count = trip_bound_count - 1;
        // SAFETY: the caller's contract
        Ok(unsafe {
            Columns {
                station_count: station_count as usize,
                trip_first_event: copied(trip_first_event, trip_bound_count),
                ev_station: copied(ev_station, event_count),
                ev_dep_sec: copied(ev_dep_sec, event_count),
                ev_arr_sec: copied(ev_arr_sec, event_count),
                no_boarding: copied(no_boarding, access_len),
                no_alighting: copied(no_alighting, access_len),
                day_patterns: day_patterns(slice(pattern_first_word, pattern_count),
                                           slice(pattern_word_start, pattern_count + 1),
                                           slice(pattern_words, pattern_words_len),
                                           slice(every_day_patterns, every_day_len)),
                trip_day_pattern: copied(trip_day_pattern, trip_count),
                trip_quality: copied(trip_quality, trip_count),
                regular_departure: copied(regular_departure, regular_departure_len),
                change_minutes: copied(change_minutes, station_count),
                check_in_minutes: copied(check_in_minutes, station_count),
                check_in: copied(check_in, check_in_len),
                city_start: copied(city_start, city_start_len),
                city_stations: copied(city_stations, city_stations_len),
                feed_first_trip: copied(feed_first_trip, feed_len),
                feed_last_day: copied(feed_last_day, feed_len),
            }
        })
    });
    copied_columns.map_or(std::ptr::null_mut(), |columns| Box::into_raw(Box::new(columns)))
}

/// The timetable of the columns, which it takes, for searches in the mode and over the horizon as a request names them,
/// today an epoch day; each search on it spreads over up to `threads` threads. Null if they don't make one.
///
/// # Safety
/// `columns` came from [`railradius_store_columns`] and is passed here once; the texts are UTF-8 of their lengths.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_timetable_build(
    columns: *mut Columns, mode: *const u8, mode_len: i64, horizon: *const u8, horizon_len: i64, today: i32,
    threads: i32,
) -> *const ServerTimetable {
    // SAFETY: the caller's contract
    let (columns, mode, horizon) =
        unsafe { (Box::from_raw(columns), text(mode, mode_len), text(horizon, horizon_len)) };
    let built = guarded(|| {
        let (mode, horizon) = (Mode::parse(&mode)?, Horizon::parse(&horizon)?);
        Ok(ServerTimetable {
            table: build(&ColumnsSource::new(&columns), today, mode, horizon)?,
            serial: SERIALS.fetch_add(1, Ordering::Relaxed),
            threads: usize::try_from(threads).map_err(|_| "Negative threads".to_string())?.max(1),
        })
    });
    built.map_or(std::ptr::null(), |timetable| Arc::into_raw(Arc::new(timetable)))
}

/// Lets go of the timetable; searches still running on it keep it until they are closed.
///
/// # Safety
/// `timetable` came from [`railradius_timetable_build`] and is freed once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_timetable_free(timetable: *const ServerTimetable) {
    // SAFETY: the caller's contract
    drop(unsafe { Arc::from_raw(timetable) });
}

/// Starts a search from the station index, or a city's, numbered on after the stations ([`NO_START`] for a start the
/// store doesn't know: it finds nothing), for journeys of at most so many minutes ([`crate::engine::NO_JOURNEY_LIMIT`]:
/// any). It stops once `deadline_nanos` from now have passed (`i64::MAX`: never). `kept_scratches` is how many searches
/// the caller runs at once: a scratch of another timetable is dropped only to stay within that. Null if it can't start.
///
/// # Safety
/// `timetable` is live.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_search_start(
    timetable: *const ServerTimetable, start: i32, max_transfers: i32, min_wait_minutes: i32, max_wait_minutes: i32,
    max_journey_minutes: i32, deadline_nanos: i64, kept_scratches: i32,
) -> *mut ServerSearch {
    let started = guarded(|| {
        // SAFETY: the caller's contract; the Arc the timetable's pointer holds stays with the caller
        let owner = unsafe {
            Arc::increment_strong_count(timetable);
            Arc::from_raw(timetable)
        };
        let max_transfers = usize::try_from(max_transfers).map_err(|_| "Negative transfers".to_string())?;
        let lent = start != NO_START;
        let running = lent.then(|| {
            let rounds = Rounds::new(Query {
                start: start as usize,
                min_wait_minutes,
                max_wait_minutes,
                max_transfers,
                max_journey_minutes: journey_limit(max_journey_minutes),
            });
            let (own, other) = {
                let scratches = &mut *scratches();
                let taken = take(&mut scratches.idle, owner.serial, scratches.lent, kept_scratches.max(0) as usize);
                scratches.lent += 1;
                taken
            };
            drop(other);
            (rounds, own.unwrap_or_else(|| Scratch::new(&owner.table, owner.threads)))
        });
        let deadline = Some(deadline_nanos).filter(|&nanos| nanos != NO_DEADLINE)
            .and_then(|nanos| Instant::now().checked_add(Duration::from_nanos(nanos.max(0) as u64)));
        Ok(ServerSearch { owner, lent, running, deadline, round_paths: Vec::new(), result: ResultColumns::default() })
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
    let ServerSearch { owner, running, deadline, round_paths, .. } = unsafe { &mut *search };
    round_paths.clear();
    let Some((rounds, scratch)) = running else { return NO_ROUND };
    if rounds.has_next(scratch) && deadline.is_some_and(|deadline| Instant::now() >= deadline) {
        return STOPPED;
    }
    let ran = guarded(|| {
        let table = &owner.table;
        let Some(stations) = rounds.next(table, scratch) else { return Ok(NO_ROUND) };
        *round_paths = scratch.rows(table, &stations);
        Ok(stations.len() as i64)
    });
    ran.unwrap_or_else(|()| {
        *running = None;
        FAILED
    })
}

/// The paths of the last round, seven values each ([`Scratch::rows`]).
///
/// # Safety
/// `search` is live; the values last until its next call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_search_round_paths(search: *const ServerSearch) -> *const u32 {
    // SAFETY: the caller's contract
    unsafe { (*search).round_paths.as_ptr() }
}

/// Works out the result of the finished search, whose columns [`railradius_result_column`] then hands out: 0, or
/// [`FAILED`].
///
/// # Safety
/// `search` is live and used by one thread at a time.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_search_result(search: *mut ServerSearch) -> i64 {
    // SAFETY: the caller's contract
    let ServerSearch { owner, running, result, .. } = unsafe { &mut *search };
    let worked_out = guarded(|| {
        Ok(running.as_ref().map_or_else(
            || ResultColumns {
                label_of: vec![NO_LABEL; owner.table.station_count],
                frequency: vec![0; owner.table.station_count],
                ..ResultColumns::default()
            },
            |(_, scratch)| ResultColumns::of(&owner.table, scratch)))
    });
    match worked_out {
        Ok(columns) => {
            *result = columns;
            0
        }
        Err(()) => {
            *running = None;
            FAILED
        }
    }
}

/// One column of the result ([`COLUMN_TRIP`] and on) and its length, after [`railradius_search_result`]; null for an
/// unknown column.
///
/// # Safety
/// `search` is live; `len` points to an i64. The values last until the search's next call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_result_column(search: *const ServerSearch, column: i32, len: *mut i64)
                                                  -> *const c_void {
    // SAFETY: the caller's contract
    let result = unsafe { &(*search).result };
    let (ptr, count): (*const c_void, usize) = match column {
        COLUMN_TRIP => (result.trip.as_ptr().cast(), result.trip.len()),
        COLUMN_PREVIOUS => (result.previous.as_ptr().cast(), result.previous.len()),
        COLUMN_DURATION_MINUTES => (result.duration_minutes.as_ptr().cast(), result.duration_minutes.len()),
        COLUMN_BOARD_INDEX => (result.board_idx.as_ptr().cast(), result.board_idx.len()),
        COLUMN_ALIGHT_INDEX => (result.alight_idx.as_ptr().cast(), result.alight_idx.len()),
        COLUMN_TRANSFERS => (result.transfers.as_ptr().cast(), result.transfers.len()),
        COLUMN_LABEL_OF => (result.label_of.as_ptr().cast(), result.label_of.len()),
        COLUMN_FREQUENCY => (result.frequency.as_ptr().cast(), result.frequency.len()),
        _ => return std::ptr::null(),
    };
    // SAFETY: the caller's contract
    unsafe { *len = count as i64 };
    ptr
}

/// Ends the search; its scratch goes to a later search on the timetable, unless the search failed.
///
/// # Safety
/// `search` came from [`railradius_search_start`] and is closed once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_search_close(search: *mut ServerSearch) {
    // SAFETY: the caller's contract
    let search = unsafe { Box::from_raw(search) };
    if search.lent {
        let mut scratches = scratches();
        scratches.lent -= 1;
        if let Some((_, scratch)) = search.running {
            scratches.idle.push((search.owner.serial, scratch));
        }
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

fn scratches() -> MutexGuard<'static, Scratches> {
    SCRATCHES.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Takes out of the idle ones the timetable's latest. If it has none and a new one would be more than `kept` beside the
/// `lent` and idle ones, takes out the oldest of another, to be dropped.
fn take<T>(idle: &mut Vec<(u64, T)>, serial: u64, lent: usize, kept: usize) -> (Option<T>, Option<T>) {
    if let Some(at) = idle.iter().rposition(|&(of, _)| of == serial) {
        return (Some(idle.remove(at).1), None);
    }
    (None, (!idle.is_empty() && lent + idle.len() >= kept).then(|| idle.remove(0).1))
}

/// The value; or, on an error or a panic, the message kept as the thread's last error.
pub(crate) fn guarded<T>(work: impl FnOnce() -> Result<T, String>) -> Result<T, ()> {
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
pub(crate) unsafe fn text(ptr: *const u8, len: i64) -> String {
    // SAFETY: the caller's contract
    String::from_utf8_lossy(unsafe { slice(ptr, len) }).into_owned()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::engine::NO_JOURNEY_LIMIT;

    /// The timetable of one trip from station 0 at 08:00 to station 1 at 08:20, every day.
    fn one_trip_timetable() -> *const ServerTimetable {
        let (trip_first_event, ev_station, ev_dep_sec, ev_arr_sec) = ([0, 2], [0, 1], [28_800, -1], [-1, 30_000]);
        let (trip_day_pattern, trip_quality, regular_departure) = ([0], [0u8], [0b11u64]);
        let (no_boarding, no_alighting) = ([0u64], [0u64]);
        let (first_words, word_start, every_day) = ([0], [0, 0], [0]);
        let (change_minutes, check_in_minutes, check_in) = ([0u8; 2], [0u8; 2], [0u64]);
        // SAFETY: each pointer has the length passed with it
        unsafe {
            let columns = railradius_store_columns(2, trip_first_event.as_ptr(), 2, ev_station.as_ptr(),
                                                   ev_dep_sec.as_ptr(), ev_arr_sec.as_ptr(), 2,
                                                   no_boarding.as_ptr(), no_alighting.as_ptr(), 1,
                                                   trip_day_pattern.as_ptr(), trip_quality.as_ptr(),
                                                   regular_departure.as_ptr(), 1, first_words.as_ptr(),
                                                   word_start.as_ptr(), 1, [0u64; 0].as_ptr(), 0, every_day.as_ptr(),
                                                   1, change_minutes.as_ptr(), check_in_minutes.as_ptr(),
                                                   check_in.as_ptr(), 1, [0].as_ptr(), [20_003].as_ptr(), 1,
                                                   [0, 2].as_ptr(), 2, [0, 1].as_ptr(), 2);
            railradius_timetable_build(columns, b"live".as_ptr(), 4, b"4w".as_ptr(), 2, 20_000, 2)
        }
    }

    #[test]
    fn a_search_hands_out_its_rounds_and_its_result_as_columns() {
        let timetable = one_trip_timetable();
        // SAFETY: timetable and search are live until freed at the end
        unsafe {
            let serial = (*timetable).serial;
            let search = railradius_search_start(timetable, 0, 2, 0, 180, NO_JOURNEY_LIMIT, NO_DEADLINE, 1);
            railradius_timetable_free(timetable);
            assert_eq!(railradius_search_next_round(search), 1);
            // The train has no calendar: it goes on though its feed's timetable ends
            assert_eq!(std::slice::from_raw_parts(railradius_search_round_paths(search), 7), [1, 0, 20, 0, 28, 28, 28]);
            while railradius_search_next_round(search) != NO_ROUND {
                assert!((*search).round_paths.is_empty());
            }
            assert_eq!(railradius_search_result(search), 0);
            let column = |column| {
                let mut len = 0;
                let values = railradius_result_column(search, column, &mut len).cast::<i32>();
                std::slice::from_raw_parts(values, len as usize)
            };
            assert_eq!((column(COLUMN_TRIP), column(COLUMN_DURATION_MINUTES)), (&[0][..], &[20][..]));
            assert_eq!(column(COLUMN_LABEL_OF), [NO_LABEL, 0]);
            assert_eq!(column(COLUMN_FREQUENCY), [0, 28 << 16 | 28 << 8 | 28]);
            // The last search of a freed timetable takes its scratch with it
            railradius_search_close(search);
            assert!(scratches().idle.iter().all(|&(of, _)| of != serial));
        }
    }

    #[test]
    fn a_search_past_its_deadline_or_without_a_start_runs_no_round() {
        let timetable = one_trip_timetable();
        // SAFETY: timetable and searches are live until freed at the end
        unsafe {
            for (start, deadline, answer) in [(0, 0, STOPPED), (NO_START, NO_DEADLINE, NO_ROUND)] {
                let search = railradius_search_start(timetable, start, 2, 0, 180, NO_JOURNEY_LIMIT, deadline, 1);
                assert_eq!(railradius_search_next_round(search), answer);
                if answer == NO_ROUND {
                    assert_eq!(railradius_search_result(search), 0);
                    assert_eq!((*search).result.label_of, [NO_LABEL; 2]);
                }
                railradius_search_close(search);
            }
            railradius_timetable_free(timetable);
        }
    }

    #[test]
    fn a_start_takes_its_timetables_idle_scratch_or_makes_room_for_one() {
        let mut idle = vec![(1, 'a'), (2, 'b'), (1, 'c')];
        assert_eq!(take(&mut idle, 1, 0, 3), (Some('c'), None));
        assert_eq!(take(&mut idle, 3, 0, 3), (None, None));
        assert_eq!(take(&mut idle, 3, 1, 3), (None, Some('a')));
        assert_eq!(idle, [(2, 'b')]);
        assert_eq!(take(&mut vec![], 3, 4, 1), (None::<char>, None));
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
