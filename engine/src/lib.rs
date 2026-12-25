//! RailRadius's search in Rust (#273). Built to WebAssembly it is the page's browser engine on the browser's timetable
//! file of one region (`frontend/engine/`, #12); built as a native library the server runs it on its whole store
//! through Java's FFM API (`native`). `scripts/engine.sh` builds both and checks that the browser engine shows what the
//! server shows (#10).
//!
//! The browser searches with [`fast`], the server still with the search ported from Java (`search`). What only that one
//! and the tests that compare the two need is left out of the browser's build.

mod blocks;
mod data_file;
#[cfg_attr(target_arch = "wasm32", allow(dead_code))]
mod days;
mod engine;
mod fast;
mod stations;
mod time;

#[cfg(any(test, not(target_arch = "wasm32")))]
#[cfg_attr(not(test), allow(dead_code))]
mod search;
#[cfg(any(test, not(target_arch = "wasm32")))]
mod store;

#[cfg(not(target_arch = "wasm32"))]
mod native;
#[cfg(target_arch = "wasm32")]
mod wasm;

pub use engine::Engine;
