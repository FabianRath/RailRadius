//! The legs of the stop sequences, numbered: what the models of the times know a place by.

use super::*;

/// Sorts keys that hold a value in their low bits: one sort for everything here, as each kind takes kilobytes.
#[inline(never)]
pub(super) fn sort(keys: &mut [u64]) {
    keys.sort_unstable();
}

/// Numbers equal keys alike, in ascending order. Each key holds its place in the low `PLACE_BITS`; answers the
/// numbers by place and the first key of each number.
#[inline(never)]
pub(super) fn numbered(mut keys: Vec<u64>) -> (Vec<u32>, Vec<u64>) {
    sort(&mut keys);
    let mut numbers = vec![0; keys.len()];
    let mut firsts: Vec<u64> = Vec::new();
    for key in keys {
        if firsts.last().is_none_or(|first| first >> PLACE_BITS != key >> PLACE_BITS) { firsts.push(key); }
        numbers[key as usize & ((1 << PLACE_BITS) - 1)] = firsts.len() as u32 - 1;
    }
    (numbers, firsts)
}

// Up to 16 million stops of sequences, a million stations and a million different legs
pub(super) const PLACE_BITS: u32 = 24;

pub(super) const NUMBER_BITS: u32 = 20;

pub(super) const NUMBER_MASK: u32 = (1 << NUMBER_BITS) - 1;

/// The legs of the sequences, numbered: from a station to the next one. And the places: a leg with the stop after it.
pub(super) struct Net<'a> {
    pub(super) sequences: &'a [Vec<u32>],
    /// Where each sequence's legs begin in the two after it.
    pub(super) starts: Vec<usize>,
    pub(super) legs: Vec<u32>,
    pub(super) places: Vec<u32>,
    pub(super) place_count: usize,
    pub(super) ends: Vec<(u32, u32)>,
    /// The leg the other way, or none.
    pub(super) back: Vec<u32>,
}

impl<'a> Net<'a> {
    pub(super) fn new(sequences: &'a [Vec<u32>]) -> Self {
        let mut starts = vec![0];
        let mut keys = Vec::new();
        let key = |a: u32, b: u32, place: usize| {
            u64::from(a) << (PLACE_BITS + NUMBER_BITS) | u64::from(b & NUMBER_MASK) << PLACE_BITS | place as u64
        };
        for stops in sequences {
            for i in 1..stops.len() { keys.push(key(stops[i - 1], stops[i], keys.len())); }
            starts.push(keys.len());
        }
        let (legs, firsts) = numbered(keys);
        let stations = |key: &u64| {
            ((key >> (PLACE_BITS + NUMBER_BITS)) as u32, (key >> PLACE_BITS) as u32 & NUMBER_MASK)
        };
        let ends: Vec<(u32, u32)> = firsts.iter().map(stations).collect();
        let leg_of = |&(from, to): &(u32, u32)| ends.binary_search(&(to, from)).map_or(NONE, |leg| leg as u32);
        let back = ends.iter().map(leg_of).collect();
        let mut keys = Vec::with_capacity(legs.len());
        for sequence in 0..sequences.len() {
            for i in starts[sequence]..starts[sequence + 1] {
                keys.push(key(legs[i], if i + 1 < starts[sequence + 1] { legs[i + 1] } else { NONE }, i));
            }
        }
        let (places, firsts) = numbered(keys);
        let place_count = firsts.len();
        Net { sequences, starts, legs, places, place_count, ends, back }
    }

    pub(super) fn legs_of(&self, sequence: u32) -> &[u32] {
        &self.legs[self.starts[sequence as usize]..self.starts[sequence as usize + 1]]
    }

    pub(super) fn places_of(&self, sequence: u32) -> &[u32] {
        &self.places[self.starts[sequence as usize]..self.starts[sequence as usize + 1]]
    }
}
