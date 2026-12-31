//! The WebAssembly interface of the updater, a module of its own (`frontend/engine/update.wasm`, built with the
//! `updater` feature): the newer browser timetable file of an older one and an update (`updates`), which the search
//! engine then loads. Only a page that applies an update downloads it.

use crate::updates;
use crate::wasm_io::{answer, taken};

/// The browser timetable file that an update makes of the one the page kept; it is then in the output buffer.
///
/// # Safety
/// Each pointer and its length came from `alloc` and are passed here once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn update(old_ptr: *mut u8, old_len: usize, update_ptr: *mut u8, update_len: usize) -> i32 {
    // SAFETY: the caller's contract
    let (old, update) = unsafe { (taken(old_ptr, old_len), taken(update_ptr, update_len)) };
    answer(updates::changes::apply(&old, &update).map(|new| (0, new)))
}

