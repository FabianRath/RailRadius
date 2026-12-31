//! An update (#486): what turns the browser timetable file a browser has kept into the next one. Which of its
//! stations, stop sequences and trips stay, which days they run now, and the new ones, told by the models of the packed
//! file, which learn the older file first. A weekly refresh or two change little, so an update is a small part of the
//! packed file.
//!
//! Both sides build one timetable of both files (stations and stop sequences: the older one's, then the new ones), fill
//! it in, and drop what is gone; [`order::into_file`](super::order::into_file) then puts it into the file's order.
//! [`code`] names the phases. Each runs both ways, as every model does: the packer also has a [`Truth`], the newer
//! timetable in the numbers of the timetable of both, and asks it what to tell; the unpacker's is empty.
//!
//! The file: magic, the versions (as the packed file's), a checksum of the older file and one of the newer, whether a
//! trip of the newer one runs every day, then one stream.

/// Rows of up to four numbers that together are a context each, as [`ask`] takes them.
macro_rules! rows {
    ($(($($number:expr),+)),+ $(,)?) => { [$({
        let given = [$($number as u32),+];
        let mut row = [0; 4];
        row[..given.len()].copy_from_slice(&given);
        row
    }),+] };
}

mod kept;
mod packer;
mod sequences;
mod staying;
mod stations;
mod text;
mod trips;

use std::collections::{HashMap, HashSet};

use super::UPDATE_KINDS;
use super::choice::{Choice, HASHED};
use super::coder::{Bits, LEAST_LINE_BITS, MOST_LINE_BITS, Model, Pack, Unpack};
use super::day_sets::{self, Around, Patterns, Set, has};
use super::days::{self, NO_PATTERN, Now, Older, differ, hash_of, to_set};
use super::order::{self, feeds, with_trips};
use super::places::Places;
use super::rides::{NO_EVENT, Was};
use super::table::Table;
use super::times::{self, Before, NONE, New};
use super::timetable::{NO_TIME, Timetable, bits};
use super::{VERSION, lookups, sequences as packed_sequences, stations as packed_stations};
use crate::quick::{self, checksum};

use kept::{Known, OldTrips, OlderFile};
use packer::{Truth, feeds_now, matching, new_trips};
use sequences::Sequences;
use stations::{Numbers, Stations};
use staying::Staying;
use text::text;

const MAGIC: &[u8; 4] = b"RRPU";
// Learning the older trips' days takes some decisions for each
const LOOKUPS_PER_TRIP: u64 = 20;
const TRIP: usize = UPDATE_KINDS + 2;
const FEED: usize = UPDATE_KINDS + 4;
const STATION: usize = UPDATE_KINDS + 5;
const TEXT: usize = UPDATE_KINDS + 6;

/// One with a table that suits the region's size.
fn model_for<B: Bits>(old: &Timetable, end: B) -> Model<B> {
    Model::with_lines(end, ((old.trip_sequence.len() as u32 | 1).ilog2() + 2).clamp(LEAST_LINE_BITS, MOST_LINE_BITS))
}

/// A browser timetable file as both sides of an update take it, and whether it has trips that run every day.
fn prepared(file: &[u8]) -> Result<(Timetable, bool), String> {
    let mut c = Timetable::read(file)?;
    c.even_out_profiles()?;
    c.sequence_feed = feeds(&c);
    let every_day = c.mark_every_day();
    Ok((c, every_day))
}

/// What turns the older browser timetable file into the newer one, checked: applying it gives the newer file as its
/// packed file unpacks to, byte for byte. `today` is the first day the newer file was built for (`PastDays`), an epoch
/// day.
pub fn make(old: &[u8], new: &[u8], today: i32) -> Result<Vec<u8>, String> {
    let canonical = |file| quick::unpack(&quick::pack(file)?);
    let (old, new): (Vec<u8>, Vec<u8>) = (canonical(old)?, canonical(new)?);
    let (before, _) = prepared(&old)?;
    let (after, every_day) = prepared(&new)?;
    let mut model = model_for(&before, Pack::default());
    code(&mut model, &before, &Truth::of(&before, &after), today);
    let mut update = [&MAGIC[..], &VERSION.to_le_bytes(), &checksum(&old), &checksum(&new)].concat();
    update.push(u8::from(every_day));
    update.extend(std::mem::take(&mut model.end).finish());
    if apply(&old, &update)? != new {
        return Err("Updated, the timetable is another".to_string());
    }
    Ok(update)
}

/// The newer browser timetable file of the older one and an update from it. Fails for any other file than the one the
/// update was made from, so damaged bytes are never learned from.
pub fn apply(old: &[u8], update: &[u8]) -> Result<Vec<u8>, String> {
    if update.get(..MAGIC.len()) != Some(&MAGIC[..]) || update.get(4..8) != Some(&VERSION.to_le_bytes()[..]) {
        return Err("No update of this format".to_string());
    }
    let (Some(before), Some(after), Some((&every_day, stream))) =
        (update.get(8..16), update.get(16..24), update.get(24..).and_then(<[u8]>::split_first))
    else {
        return Err("The update is damaged".to_string());
    };
    if checksum(old) != before {
        return Err("The update is of another file".to_string());
    }
    let (old, _) = prepared(old)?;
    let mut model = model_for(&old, Unpack::new(stream));
    model.give_up_after(lookups(stream.len()) + LOOKUPS_PER_TRIP * old.trip_sequence.len() as u64);
    let mut new = code(&mut model, &old, &Truth::default(), 0);
    if every_day != 0 {
        new.unmark_every_day();
    }
    let new = order::into_file(new)?;
    if checksum(&new) != after {
        return Err("The update is damaged".to_string());
    }
    Ok(new)
}

/// One decision, predicted by such contexts: here, as each place that asks would take its own copy of the hashing.
#[inline(never)]
fn ask<B: Bits>(m: &mut Model<B>, kind: usize, node: u32, bit: u32, rows: &[[u32; 4]], choice: u32) -> u32 {
    let mut contexts = [0; 8];
    for (context, row) in contexts.iter_mut().zip(rows) {
        *context = context!(row[0], row[1], row[2], row[3]);
    }
    m.decide(kind, node, bit, &contexts[..rows.len()], choice)
}

fn log(number: u32) -> u32 {
    u32::BITS - number.leading_zeros()
}

/// The update, told from the older timetable: answers the newer one when unpacking, nothing when packing.
fn code<B: Bits>(m: &mut Model<B>, old: &Timetable, truth: &Truth, today: i32) -> Timetable {
    let new = &truth.new;
    let today = m.number(TEXT, today as u32, &[context!(2)], 0) as i32;
    let mut c = Timetable {
        ids: old.ids.clone(),
        names: old.names.clone(),
        countries: old.countries.clone(),
        latitudes: old.latitudes.clone(),
        longitudes: old.longitudes.clone(),
        change_minutes: old.change_minutes.clone(),
        check_in_minutes: old.check_in_minutes.clone(),
        ..Default::default()
    };
    for (block, (before, new)) in c.copied.iter_mut().zip(old.copied.iter().zip(&new.copied)) {
        *block = text(m, before, new);
    }

    let mut stations = stations::stations(m, &mut c, old, truth);
    let mut sequences = sequences::known::<B>(&mut c, old, new, &stations);
    let feeds = sequences::feeds(m, &mut c, old, new, &sequences);
    let mut before = kept::old_trips(m, &c, old, new, &sequences.now, feeds, today);
    let staying = staying::staying(m, &c, old, new, &sequences, &mut before, feeds);
    let has_kept = sequences::moved_feeds(m, &mut c, new, &sequences, &before.trips, &staying.kept);
    let so_far = sequences::new_sequences(m, &mut c, new, &mut sequences, &mut stations, &has_kept, feeds);
    stations::rest_of_stations(m, &mut c, old, truth, &mut stations, so_far);
    let times = trips::new_times(m, &mut c, old, new, &sequences, &before.trips, &staying);
    trips::assemble(m, &mut c, old, truth, before, staying, times, feeds);
    if !B::UNPACKS {
        return Timetable::default();
    }
    let mut gone = stations.gone;
    gone.resize(c.latitudes.len(), false);
    without_stations(c, &gone)
}

/// The timetable without the gone stations, which no sequence stops at any more.
fn without_stations(mut c: Timetable, gone: &[bool]) -> Timetable {
    let mut number = vec![0; c.ids.len()];
    let kept: Vec<usize> = (0..c.ids.len()).filter(|&station| gone.get(station) != Some(&true)).collect();
    for (new, &old) in kept.iter().enumerate() {
        number[old] = new as u32;
    }
    for station in c.sequences.iter_mut().flatten() {
        *station = number[*station as usize];
    }
    fn only<T: Clone>(all: &[T], kept: &[usize]) -> Vec<T> {
        kept.iter().map(|&station| all[station].clone()).collect()
    }
    c.ids = only(&c.ids, &kept);
    c.names = only(&c.names, &kept);
    c.countries = only(&c.countries, &kept);
    c.latitudes = only(&c.latitudes, &kept);
    c.longitudes = only(&c.longitudes, &kept);
    c.change_minutes = only(&c.change_minutes, &kept);
    c.check_in_minutes = only(&c.check_in_minutes, &kept);
    c
}
