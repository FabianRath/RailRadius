//! The quick file's part of the engine's native interface (`native`): Java's `NativeEngine` hands over file names, so
//! the files never go through its heap.

use std::fs;

use crate::native::{guarded, text};

const FAILED: i32 = -1;

/// Writes the quick file of the browser timetable file at `from` to `to`: 0, or -1 with the thread's last error.
///
/// # Safety
/// Each pointer and its length give a path in UTF-8.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_pack_file(from: *const u8, from_len: i64, to: *const u8, to_len: i64) -> i32 {
    // SAFETY: the caller's contract
    unsafe { convert(from, from_len, to, to_len, super::pack) }
}

/// The way back, which the server's tests take to read what it packed.
///
/// # Safety
/// As [`railradius_pack_file`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn railradius_unpack_file(from: *const u8, from_len: i64, to: *const u8, to_len: i64) -> i32 {
    // SAFETY: the caller's contract
    unsafe { convert(from, from_len, to, to_len, super::unpack) }
}

/// Writes what `converted` makes of the file at `from` to `to`: 0, or -1 with the thread's last error.
///
/// # Safety
/// Each pointer and its length give a path in UTF-8.
pub(crate) unsafe fn convert(from: *const u8, from_len: i64, to: *const u8, to_len: i64,
                             converted: impl FnOnce(&[u8]) -> Result<Vec<u8>, String>) -> i32 {
    // SAFETY: the caller's contract
    let (from, to) = unsafe { (text(from, from_len), text(to, to_len)) };
    let done = guarded(|| {
        let file = fs::read(&from).map_err(|error| format!("Could not read {from}: {error}"))?;
        fs::write(&to, converted(&file)?).map_err(|error| format!("Could not write {to}: {error}"))
    });
    if done.is_ok() { 0 } else { FAILED }
}
