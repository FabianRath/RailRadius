//! The updates of the browser timetable file (#486, `update`) and what tells them: each value coded by what is known of
//! the timetable so far, the older file's first. Every part's code runs both ways: with a packing [`Model`](coder::Model)
//! it writes its columns, with an unpacking one it fills them in, so the two can't drift apart.
//!
//! The server writes an update and the browser applies it: both use nothing but basic `f32` and integer arithmetic,
//! which the native library and WebAssembly round alike. The checksum of the newer file tells if they ever did not.
//! Damaged bytes can send the reader on for ever, so the page checks the update's hash first, the model gives up after
//! far more decisions than its bytes can hold, and what costs more than a decision each is bounded where it grows.

#[macro_use]
mod coder;
mod choice;
mod day_sets;
mod days;
mod departures;
mod letters;
#[cfg(not(target_arch = "wasm32"))]
mod native;
mod order;
mod places;
mod rides;
mod sequences;
mod stations;
mod table;
#[cfg(test)]
mod tests;
mod times;
mod timetable;
pub(crate) mod update;



use crate::data_file::FORMAT_VERSION;

/// Each part numbers its kinds of values from its first one on.
const STATION_KINDS: usize = 0;
const SEQUENCE_KINDS: usize = 16;
const TIME_KINDS: usize = 24;
const DAY_KINDS: usize = 40;
const PLACE_KINDS: usize = 56;
// An update is one model: these lie beside those of the parts it takes
const UPDATE_KINDS: usize = 33;

// Raised with every change of a model or of the head: the server and the page's module must have the same, and a page
// with another one takes the quick file. A test holds the bytes of an update of the fixture to it
const MODELS_VERSION: u32 = 2;
const VERSION: u32 = (FORMAT_VERSION as u32) << 8 | MODELS_VERSION;

// How often a model may look its table up before it takes its bytes for damaged: a timetable takes some 15 a byte
const LEAST_LOOKUPS: u64 = 100_000;
const LOOKUPS_PER_BYTE: u64 = 200;

/// How often a model may look its table up for a stream of so many bytes before it takes them for damaged.
fn lookups(bytes: usize) -> u64 {
    LEAST_LOOKUPS + LOOKUPS_PER_BYTE * bytes as u64
}
