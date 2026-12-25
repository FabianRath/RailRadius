//! The search for each station's path with the fewest changes, on a timetable of its own: over four weeks or the whole
//! timetable, within a journey limit or without.

mod boarding;
mod bounds;
pub mod build;
pub mod choice;
mod common;
pub mod lists;
mod pool;
mod reach;
mod rides;
pub mod search;
mod state;
pub mod timetable;
mod window;
mod within;

#[cfg(test)]
mod oracle;
#[cfg(test)]
mod tests;
