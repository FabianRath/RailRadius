//! What both WebAssembly modules share with `engine/js/`: bytes go in through memory from [`alloc`], and what a call
//! says comes back in the output buffer ([`output_ptr`], [`output_len`]). A function answers -1 on an error, its
//! message then in the output buffer. A panic reports its message through the imported `panicked` before the module
//! traps.

use std::cell::RefCell;
use std::sync::Once;

#[link(wasm_import_module = "engine")]
unsafe extern "C" {
    fn panicked(ptr: *const u8, len: usize);
}

const ERROR: i32 = -1;
static PANIC_HOOK: Once = Once::new();

thread_local! {
    static OUTPUT: RefCell<Vec<u8>> = const { RefCell::new(Vec::new()) };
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
    OUTPUT.with_borrow(Vec::len)
}

/// The value, with its bytes in the output buffer; or [`ERROR`], with the message there.
pub(crate) fn answer(result: Result<(i32, Vec<u8>), String>) -> i32 {
    let (value, output) = match result {
        Ok(answer) => answer,
        Err(message) => (ERROR, message.into_bytes()),
    };
    OUTPUT.with_borrow_mut(|buffer| *buffer = output);
    value
}

/// The bytes the page wrote into memory from [`alloc`], which this frees when done.
///
/// # Safety
/// The pointer and length came from [`alloc`] and are passed here once.
pub(crate) unsafe fn taken(ptr: *mut u8, len: usize) -> Box<[u8]> {
    // SAFETY: alloc made exactly this slice, and the page passes it to one call only
    unsafe { Box::from_raw(std::ptr::slice_from_raw_parts_mut(ptr, len)) }
}
