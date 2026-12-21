// The Rust prototype (proto-rs) as a WebAssembly module without bindings: the host copies flat.bin into memory from
// alloc(), then calls load() and search(). Driven by bench-wasm.mjs.
#[path = "../../proto-rs/src/main.rs"]
#[allow(dead_code)]
mod proto;

use proto::{search as run, Data, Opts, Scratch};

static mut STATE: Option<(Data, Scratch)> = None;

#[no_mangle]
pub extern "C" fn alloc(len: usize) -> *mut u8 {
    let mut v = Vec::<u8>::with_capacity(len);
    let p = v.as_mut_ptr();
    std::mem::forget(v);
    p
}

#[no_mangle]
pub unsafe extern "C" fn load(ptr: *mut u8, len: usize) {
    let bytes = Vec::from_raw_parts(ptr, len, len);
    let data = Data::from_bytes(&bytes, 0);
    drop(bytes);
    let scratch = Scratch::new(&data);
    STATE = Some((data, scratch));
}

#[no_mangle]
pub unsafe extern "C" fn search(start: u32, max_transfers: u32) -> u32 {
    let (data, scratch) = (*std::ptr::addr_of_mut!(STATE)).as_mut().unwrap();
    let o = Opts { tol: 0, max_t: max_transfers as usize, win_from: -proto::DAY, win_to: 2 * proto::DAY };
    run(data, scratch, start, &o);
    scratch.res_touched.len() as u32
}
