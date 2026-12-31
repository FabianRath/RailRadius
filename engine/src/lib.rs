//! RailRadius's search in Rust (#273). Built to WebAssembly it is the page's browser engine on the browser's timetable
//! file of one region (`frontend/engine/`, #12); built as a native library the server runs it on its whole store
//! through Java's FFM API (`native`). `scripts/engine.sh` builds both and checks that the browser engine shows what the
//! server shows (#10).

// The unpacker takes from the search only what reads and writes the timetable file
#![cfg_attr(feature = "unpacker", allow(dead_code, unused_imports))]

mod blocks;
mod data_file;
mod days;
// The server takes only the journey limit from it; the rest is the browser's
#[cfg_attr(not(target_arch = "wasm32"), allow(dead_code))]
mod engine;
// The server only writes updates and the page only applies them
#[cfg_attr(target_arch = "wasm32", allow(dead_code))]
mod packed;
// The server only packs and the page only unpacks
#[cfg_attr(target_arch = "wasm32", allow(dead_code))]
mod quick;
mod search;
mod stations;
mod time;

#[cfg(not(target_arch = "wasm32"))]
mod native;
#[cfg(not(target_arch = "wasm32"))]
mod result;
// The page's two modules: the search's, and the unpacker's, which applies updates
#[cfg(all(target_arch = "wasm32", feature = "unpacker"))]
mod unpacker;
#[cfg(all(target_arch = "wasm32", not(feature = "unpacker")))]
mod wasm;
#[cfg(target_arch = "wasm32")]
mod wasm_io;
