//! RailRadius's search in Rust (#273): the server's search, ported line for line from its Java, on the browser's
//! timetable file of one region. Built to WebAssembly it is the page's browser engine (`frontend/engine/`, #12);
//! `scripts/engine.sh` builds it and checks it finds exactly what the server finds (#10).

mod blocks;
mod data_file;
mod days;
mod engine;
mod search;
mod snapshot;
mod store;
mod time;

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
