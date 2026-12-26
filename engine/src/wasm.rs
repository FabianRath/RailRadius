//! The engine's WebAssembly interface, which `engine/js/engine.js` wraps for the page and Node. Strings go in as
//! UTF-8 the page writes into memory from [`alloc`]; text comes back in the output buffer ([`output_ptr`],
//! [`output_len`]). A function answers -1 on an error, its message then in the output buffer. A panic reports its
//! message through the imported `panicked` before the module traps.

use std::cell::RefCell;
use std::sync::Once;

use crate::engine::{Engine, Found, Options};

#[link(wasm_import_module = "engine")]
unsafe extern "C" {
    /// Hands the page a round's newly shown stations as rows of [`ROW_LEN`] numbers.
    fn on_round(ptr: *const u32, len: usize);
    fn panicked(ptr: *const u8, len: usize);
}

const ERROR: i32 = -1;
// Station (its place in `stations`), transfers, minutes, and 1 if the path is only estimated
const ROW_LEN: usize = 4;
static PANIC_HOOK: Once = Once::new();

thread_local! {
    static ENGINE: RefCell<Engine> = RefCell::new(Engine::default());
    static OUTPUT: RefCell<String> = const { RefCell::new(String::new()) };
}

/// Room for `len` bytes the page writes a string or file into; the call it is passed to frees it.
#[unsafe(no_mangle)]
pub extern "C" fn alloc(len: usize) -> *mut u8 {
    PANIC_HOOK.call_once(|| {
        std::panic::set_hook(Box::new(|info| {
            let message = info.to_string();
            // SAFETY: the page reads the message from memory before the module traps
            unsafe { panicked(message.as_ptr(), message.len()) }
        }));
    });
    Box::into_raw(vec![0u8; len].into_boxed_slice()).cast()
}

#[unsafe(no_mangle)]
pub extern "C" fn output_ptr() -> *const u8 {
    OUTPUT.with_borrow(|output| output.as_ptr())
}

#[unsafe(no_mangle)]
pub extern "C" fn output_len() -> usize {
    OUTPUT.with_borrow(String::len)
}

/// Searches on this many threads, the calling one included, from the next load on: as many as the page can run.
#[unsafe(no_mangle)]
pub extern "C" fn use_threads(threads: usize) {
    ENGINE.with_borrow_mut(|engine| engine.use_threads(threads));
}

#[unsafe(no_mangle)]
pub extern "C" fn load(file_ptr: *mut u8, file_len: usize, today_ptr: *mut u8, today_len: usize) -> i32 {
    let file = taken(file_ptr, file_len).into_vec();
    let today = text(today_ptr, today_len);
    answer(ENGINE.with_borrow_mut(|engine| engine.load(file, &today)).map(|()| (0, String::new())))
}

/// Hands each round's stations to the page as rows of [`ROW_LEN`] numbers; answers how many there are in all.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "C" fn search(start_ptr: *mut u8, start_len: usize, max_transfers: i32, min_wait_minutes: i32,
                         max_wait_minutes: i32, mode_ptr: *mut u8, mode_len: usize, horizon_ptr: *mut u8,
                         horizon_len: usize, max_journey_minutes: i32) -> i32 {
    let (start, mode, horizon) =
        (text(start_ptr, start_len), text(mode_ptr, mode_len), text(horizon_ptr, horizon_len));
    let mut rows: Vec<u32> = Vec::new();
    let mut hand_over = |found: &[Found]| {
        rows.clear();
        rows.reserve(found.len() * ROW_LEN);
        for &Found { station, transfers, minutes, estimated } in found {
            rows.extend([station, u32::from(transfers), u32::from(minutes), u32::from(estimated)]);
        }
        // SAFETY: the page copies the rows out before this returns
        unsafe { on_round(rows.as_ptr(), rows.len()) }
    };
    let options = Options::parse(&start, max_transfers, min_wait_minutes, max_wait_minutes, &mode, &horizon,
                                 max_journey_minutes);
    let total = options.and_then(|options| {
        ENGINE.with_borrow_mut(|engine| engine.search(options, &mut hand_over))
    });
    answer(total.map(|total| (total as i32, String::new())))
}

#[unsafe(no_mangle)]
pub extern "C" fn rides(station_ptr: *mut u8, station_len: usize) -> i32 {
    let station = text(station_ptr, station_len);
    answer(ENGINE.with_borrow_mut(|engine| engine.rides(&station)).map(|json| (0, json)))
}

#[unsafe(no_mangle)]
pub extern "C" fn stations() -> i32 {
    answer(ENGINE.with_borrow_mut(Engine::stations).map(|json| (0, json)))
}

/// The value, with its text in the output buffer; or [`ERROR`], with the message there.
fn answer(result: Result<(i32, String), String>) -> i32 {
    let (value, output) = match result {
        Ok(answer) => answer,
        Err(message) => (ERROR, message),
    };
    OUTPUT.with_borrow_mut(|buffer| *buffer = output);
    value
}

/// The bytes the page wrote into memory from [`alloc`], which this frees when done.
fn taken(ptr: *mut u8, len: usize) -> Box<[u8]> {
    // SAFETY: alloc made exactly this slice, and the page passes it to one call only
    unsafe { Box::from_raw(std::ptr::slice_from_raw_parts_mut(ptr, len)) }
}

fn text(ptr: *mut u8, len: usize) -> String {
    String::from_utf8_lossy(&taken(ptr, len)).into_owned()
}
