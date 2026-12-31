//! The search for each station's path with the fewest changes, on a timetable of its own: over four weeks or the whole
//! timetable, within a journey limit or without.
//!
//! Large rounds go other ways than small ones, on several threads and with bounds. In tests the sizes from which they do
//! are tiny (`if cfg!(test)`), so that the small timetables there run that code too.

mod boarding;
mod bounds;
pub mod build;
mod choice;
#[cfg(any(test, not(target_arch = "wasm32")))]
pub mod columns;
pub mod common;
pub mod frequency;
pub mod lists;
mod phases;
mod pool;
mod reach;
mod rides;
pub mod search;
mod starts;
mod state;
pub mod timetable;
mod window;
mod within;

#[cfg(test)]
mod odd;
#[cfg(test)]
mod oracle;
#[cfg(test)]
mod random;
#[cfg(test)]
mod tests;
