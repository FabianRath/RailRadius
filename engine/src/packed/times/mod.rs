//! Each trip's stop sequence, first time and times, trip by trip. What is expected of a trip comes from the trains
//! coded before it: the one that leaves at the same minute (the same train on other days, or a longer or shorter
//! one), the last ones with the same stops, and what was seen last on each leg. As far as these agree one decision
//! says that the trip runs so; else each leg is told by itself.

mod first_time;
mod known;
mod net;
mod telling;
mod trips;
mod update;

pub use update::{Before, New, code_new};

use super::TIME_KINDS;
use super::coder::{Bits, Model, among, hash};
use super::timetable::{NO_TIME, Timetable};
use known::*;
use net::*;
use trips::*;

const MORE: usize = TIME_KINDS;

const BASE: usize = TIME_KINDS + 1;

const BASE_NEW: usize = TIME_KINDS + 2;

const ALL: usize = TIME_KINDS + 3;

const LEG: usize = TIME_KINDS + 4;

const RUN: usize = TIME_KINDS + 5;

const DWELL: usize = TIME_KINDS + 6;

const RUN_NEW: usize = TIME_KINDS + 7;

const DWELL_NEW: usize = TIME_KINDS + 8;

pub const NONE: u32 = u32::MAX;

const HOUR: i32 = 3600;

/// What may predict a decision: three numbers, and one whose neighbours share a line of the coder's table.
type Row = [i32; 4];

const MOST_ROWS: usize = 4;

#[inline(never)]
fn hashed(rows: &[Row]) -> [(u32, u32); MOST_ROWS] {
    let mut contexts = [(0, 0); MOST_ROWS];
    for (context, &[a, b, c, number]) in contexts.iter_mut().zip(rows) {
        *context = among(context!(a, b, c), number as u32);
    }
    contexts
}

/// One decision; node: below 64.
#[inline(never)]
fn ask<B: Bits>(m: &mut Model<B>, kind: usize, node: u32, bit: bool, rows: &[Row], choice: u32) -> bool {
    m.decide_among(kind, node, bit.into(), &hashed(rows)[..rows.len()], choice) == 1
}

/// A number that may be below 0.
#[inline(never)]
fn number<B: Bits>(m: &mut Model<B>, kind: usize, value: i32, rows: &[Row], choice: u32) -> i32 {
    let contexts = hashed(rows).map(|(context, _)| context);
    m.signed(kind, value, &contexts[..rows.len()], choice)
}

/// Run and dwell, seconds.
type Pair = (i32, i32);

const NO_PAIR: Pair = (NO_TIME, NO_TIME);

// Trips are numbered in 20 bits, so no table needs more
const MOST_TABLE_BITS: u32 = 22;

/// How large a table for so many is, as a power of 2.
fn table_bits<B: Bits>(m: &mut Model<B>, count: usize) -> u32 {
    let bits = m.symbol(MORE, (count + count / 4 + 2).next_power_of_two().ilog2(), 5, &[9], 9);
    assert!(bits <= MOST_TABLE_BITS, "The update is damaged");
    bits
}

/// Feed by feed, the longest sequences first: they tell most about the others.
fn coding_order(sequences: &[Vec<u32>], feeds: &[u16]) -> Vec<u32> {
    let mut keys: Vec<u64> = (0..sequences.len()).map(|s| {
        u64::from(feeds[s]) << 48 | (0xffff - sequences[s].len().min(0xffff) as u64) << 32 | s as u64
    }).collect();
    sort(&mut keys);
    keys.into_iter().map(|key| key as u32).collect()
}

fn add_departures(keys: &mut Vec<u64>, net: &Net, sequence: u32, base: i32, times: &[i32]) {
    let mut time = base;
    for (i, &leg) in net.legs_of(sequence).iter().enumerate() {
        time += if i > 0 { times[2 * i] + times[2 * i + 1] } else { 0 };
        keys.push(u64::from(leg) << 32 | time as u64);
    }
}

/// Each feed's unit for times that are no whole minutes, seconds: the largest that fits nearly all.
fn units<B: Bits>(m: &mut Model<B>, c: &Timetable, feeds: &[u16]) -> Vec<i32> {
    // 60: no other times than whole minutes
    const UNITS: [i32; 8] = [60, 30, 20, 15, 10, 6, 5, 1];
    let mut fits = vec![[0u32; UNITS.len()]; feeds.iter().max().map_or(0, |&feed| feed as usize + 1)];
    let mut met = vec![false; if B::UNPACKS { 0 } else { c.profiles.len() }];
    for (trip, &sequence) in c.trip_sequence.iter().enumerate() {
        let profile = c.trip_profile[trip] as usize;
        let times: &[i32] = if std::mem::replace(&mut met[profile], true) { &[] } else { &c.profiles[profile] };
        let fits = &mut fits[feeds[sequence as usize] as usize];
        for &time in times.iter().chain([&c.trip_base[trip]]).filter(|&&time| time != NO_TIME && time % 60 != 0) {
            for (count, unit) in fits.iter_mut().zip(UNITS) { *count += u32::from(time % unit == 0); }
        }
    }
    fits.iter().map(|fits| {
        let all = fits[UNITS.len() - 1];
        let which = fits.iter().position(|&count| count * 20 >= all * 19 && (count > 0 || all == 0)).unwrap_or(0);
        UNITS[m.symbol(RUN_NEW, which as u32, 3, &[9], 9) as usize]
    }).collect()
}
