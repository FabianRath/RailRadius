//! The packed file's part of the engine's native interface (`native`), by file names as the quick file's.

use std::thread;

use crate::quick::native::convert;

/// Writes the packed file of the browser timetable file at `from` to `to`: 0, or -1 with the thread's last error. It
/// packs on one thread, beside which the server's searches go on.
///
/// # Safety
/// Each pointer and its length give a path in UTF-8.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_pack_packed_file(from: *const u8, from_len: i64, to: *const u8,
                                                     to_len: i64) -> i32 {
    // SAFETY: the caller's contract
    unsafe { convert(from, from_len, to, to_len, |file| super::pack(file, 1)) }
}

/// The way back, which the server's tests take to read what it packed.
///
/// # Safety
/// As [`railradius_pack_packed_file`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_unpack_packed_file(from: *const u8, from_len: i64, to: *const u8,
                                                       to_len: i64) -> i32 {
    let threads = thread::available_parallelism().map_or(1, |threads| threads.get());
    // SAFETY: the caller's contract
    unsafe { convert(from, from_len, to, to_len, |file| super::unpack(file, threads)) }
}
