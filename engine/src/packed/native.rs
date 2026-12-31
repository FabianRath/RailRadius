//! The packed file's part of the engine's native interface (`native`), by file names as the quick file's.

use std::{fs, thread};

use crate::native::{guarded, text};
use crate::quick::native::convert;

const FAILED: i32 = -1;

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

/// Writes the update from the browser timetable file at `old` to the one at `new`, checked: 0, or -1 with the thread's
/// last error. `today` is the epoch day the newer file was built for.
///
/// # Safety
/// As [`railradius_pack_packed_file`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_update_file(old: *const u8, old_len: i64, new: *const u8, new_len: i64, today: i32,
                                                to: *const u8, to_len: i64) -> i32 {
    // SAFETY: the caller's contract
    let (old, new, to) = unsafe { (text(old, old_len), text(new, new_len), text(to, to_len)) };
    let done = guarded(|| {
        let update = super::update::make(&read(&old)?, &read(&new)?, today)?;
        fs::write(&to, update).map_err(|error| format!("Could not write {to}: {error}"))
    });
    if done.is_ok() { 0 } else { FAILED }
}

/// The newer file of an older one and an update, as a browser makes it; the server's tests read it back.
///
/// # Safety
/// As [`railradius_pack_packed_file`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_apply_update_file(old: *const u8, old_len: i64, update: *const u8,
                                                      update_len: i64, to: *const u8, to_len: i64) -> i32 {
    // SAFETY: the caller's contract
    let (old, update, to) = unsafe { (text(old, old_len), text(update, update_len), text(to, to_len)) };
    let done = guarded(|| {
        let new = super::update::apply(&read(&old)?, &read(&update)?)?;
        fs::write(&to, new).map_err(|error| format!("Could not write {to}: {error}"))
    });
    if done.is_ok() { 0 } else { FAILED }
}

fn read(path: &str) -> Result<Vec<u8>, String> {
    fs::read(path).map_err(|error| format!("Could not read {path}: {error}"))
}
