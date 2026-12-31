//! The WebAssembly interface of the unpacker, a module of its own (`frontend/engine/unpack.wasm`, built with the
//! `unpacker` feature): the browser timetable file of a packed file (`packed`), which the search engine then loads.
//! Only a page that takes the packed file downloads it.

use crate::engine::grow_memory;
use crate::packed;
use crate::wasm_io::{answer, taken};

/// Takes this much memory ahead, for all later calls; answers whether the browser gave it.
#[unsafe(no_mangle)]
pub extern "C" fn reserve_memory(bytes: usize) -> bool {
    grow_memory(bytes)
}

/// Unpacks on so many threads, the calling one included; the file is then in the output buffer.
///
/// # Safety
/// The pointer and length came from `alloc` and are passed here once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn unpack(file_ptr: *mut u8, file_len: usize, threads: usize) -> i32 {
    // SAFETY: the caller's contract
    let file = unsafe { taken(file_ptr, file_len) };
    answer(packed::unpack(&file, threads).map(|unpacked| (0, unpacked)))
}
