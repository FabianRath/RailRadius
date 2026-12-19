//! RailRadius's search in Rust (#273), ported line for line from the server's Java search, which it replaced. Built
//! to WebAssembly it is the page's browser engine on the browser's timetable file of one region (`frontend/engine/`,
//! #12); built as a native library the server runs it on its whole store through Java's FFM API (`native`).
//! `scripts/engine.sh` builds both and checks that the browser engine finds exactly what the server finds (#10).

mod blocks;
mod data_file;
mod days;
mod engine;
mod search;
mod snapshot;
mod store;
mod time;

#[cfg(not(target_arch = "wasm32"))]
mod native;
#[cfg(target_arch = "wasm32")]
mod wasm;

pub use days::{Horizon, Mode};
pub use engine::Engine;

impl Engine {
    /// The search snapshot from every station in the mode over the horizon, rides as store positions (strict) or as
    /// stations and times (same result): what the build check compares (#10).
    pub fn snapshot(&mut self, same_result: bool, mode: &str, horizon: &str) -> Result<String, String> {
        let (mode, horizon) = (Mode::parse(mode)?, Horizon::parse(horizon)?);
        snapshot::write(self.loaded()?, same_result, mode, horizon)
    }
}
