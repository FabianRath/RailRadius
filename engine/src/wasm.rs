//! The engine's WebAssembly interface, which `engine/js/engine.js` wraps for the page and Node. Strings go in as
//! UTF-8, and text comes back, as `wasm_io` says.

use std::cell::RefCell;

use crate::engine::{Engine, Options, grow_memory};
use crate::wasm_io::{answer as answer_bytes, taken};
#[link(wasm_import_module = "engine")]
unsafe extern "C" {
    /// Hands the page a round's newly shown stations as rows of four numbers (`Scratch::rows`).
    fn on_round(ptr: *const u32, len: usize);
}

thread_local! {
    static ENGINE: RefCell<Engine> = RefCell::new(Engine::default());
}

/// Takes this much memory ahead, for all later calls; answers whether the browser gave it.
#[unsafe(no_mangle)]
pub extern "C" fn reserve_memory(bytes: usize) -> bool {
    grow_memory(bytes)
}

/// Searches on this many threads, the calling one included, from the next load on: as many as the page can run.
#[unsafe(no_mangle)]
pub extern "C" fn use_threads(threads: usize) {
    ENGINE.with_borrow_mut(|engine| engine.use_threads(threads));
}

/// # Safety
/// Each pointer and its length came from [`alloc`] and are passed here once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn load(file_ptr: *mut u8, file_len: usize, today_ptr: *mut u8, today_len: usize) -> i32 {
    // SAFETY: the caller's contract
    let (file, today) = unsafe { (taken(file_ptr, file_len).into_vec(), text(today_ptr, today_len)) };
    answer(ENGINE.with_borrow_mut(|engine| engine.load(file, &today)).map(|()| (0, String::new())))
}

/// [`load`] of a browser timetable file already unpacked: one the page kept, or one an update made.
///
/// # Safety
/// As [`load`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn load_unpacked(file_ptr: *mut u8, file_len: usize, today_ptr: *mut u8,
                                       today_len: usize) -> i32 {
    // SAFETY: the caller's contract
    let (file, today) = unsafe { (taken(file_ptr, file_len).into_vec(), text(today_ptr, today_len)) };
    let loaded = ENGINE.with_borrow_mut(|engine| engine.load_unpacked(file, &today));
    answer(loaded.map(|()| (0, String::new())))
}

/// Where the loaded timetable file is, unpacked, until the next load; [`file_len`] says how long.
#[unsafe(no_mangle)]
pub extern "C" fn file_ptr() -> *const u8 {
    ENGINE.with_borrow(|engine| engine.file().as_ptr())
}

#[unsafe(no_mangle)]
pub extern "C" fn file_len() -> usize {
    ENGINE.with_borrow(|engine| engine.file().len())
}

/// Hands each round's stations to the page as rows of four numbers; answers how many there are in all.
///
/// # Safety
/// As [`load`].
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn search(start_ptr: *mut u8, start_len: usize, max_transfers: i32, min_wait_minutes: i32,
                                max_wait_minutes: i32, mode_ptr: *mut u8, mode_len: usize, horizon_ptr: *mut u8,
                                horizon_len: usize, max_journey_minutes: i32) -> i32 {
    // SAFETY: the caller's contract
    let (start, mode, horizon) =
        unsafe { (text(start_ptr, start_len), text(mode_ptr, mode_len), text(horizon_ptr, horizon_len)) };
    // SAFETY: the page copies the rows out before this returns
    let mut hand_over = |rows: &[u32]| unsafe { on_round(rows.as_ptr(), rows.len()) };
    let options = Options::parse(&start, max_transfers, min_wait_minutes, max_wait_minutes, &mode, &horizon,
                                 max_journey_minutes);
    let total = options.and_then(|options| {
        ENGINE.with_borrow_mut(|engine| engine.search(options, &mut hand_over))
    });
    answer(total.map(|total| (total as i32, String::new())))
}

/// # Safety
/// As [`load`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn rides(station_ptr: *mut u8, station_len: usize) -> i32 {
    // SAFETY: the caller's contract
    let station = unsafe { text(station_ptr, station_len) };
    answer(ENGINE.with_borrow_mut(|engine| engine.rides(&station)).map(|json| (0, json)))
}

#[unsafe(no_mangle)]
pub extern "C" fn stations() -> i32 {
    answer(ENGINE.with_borrow_mut(Engine::stations).map(|json| (0, json)))
}

fn answer(result: Result<(i32, String), String>) -> i32 {
    answer_bytes(result.map(|(value, output)| (value, output.into_bytes())))
}

/// # Safety
/// As [`load`].
unsafe fn text(ptr: *mut u8, len: usize) -> String {
    // SAFETY: the caller's contract
    String::from_utf8_lossy(&unsafe { taken(ptr, len) }).into_owned()
}
