//! RailRadius's search in Rust (#273). Built to WebAssembly it is the page's browser engine on the browser's timetable
//! file of one region (`frontend/engine/`, #12); built as a native library the server runs it on its whole store
//! through Java's FFM API (`native`). `scripts/engine.sh` builds both and checks that the browser engine shows what the
//! server shows (#10).

// The browser's side, which the unit tests run natively
#[cfg(any(test, target_arch = "wasm32"))]
mod blocks;
#[cfg(any(test, target_arch = "wasm32"))]
mod data_file;
mod days;
#[cfg(any(test, target_arch = "wasm32"))]
mod engine;
mod search;
#[cfg(any(test, target_arch = "wasm32"))]
mod stations;
mod time;

#[cfg(not(target_arch = "wasm32"))]
mod native;
#[cfg(not(target_arch = "wasm32"))]
mod result;
#[cfg(target_arch = "wasm32")]
mod wasm;
