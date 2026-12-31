//! An update (#486): what turns the browser timetable file a browser has kept into the next one. Which of its
//! stations, stop sequences and trips stay, which days they run now, and the new ones, told by the models of the packed
//! file, which learn the older file first. A weekly refresh or two change little, so an update is a small part of the
//! packed file.
//!
//! Both sides build one timetable of both files (stations and stop sequences: the older one's, then the new ones), fill
//! it in, and drop what is gone; [`order::into_file`](super::order::into_file) then puts it into the file's order.
//!
//! The file: magic, the versions (as the packed file's), a checksum of the older file and one of the newer, then one
//! stream.

use std::collections::HashMap;

use super::UPDATE_KINDS;
use super::choice::{Choice, HASHED};
use super::coder::{Bits, LEAST_LINE_BITS, MOST_LINE_BITS, Model, Pack, Unpack};
use super::day_sets::{Around, Patterns, Set, has};
use super::days::{self, NO_PATTERN, Now, Older, differ, hash_of, to_set};
use super::order::{self, feeds, with_trips};
use super::places::Places;
use super::rides::{NO_EVENT, Was};
use super::table::Table;
use super::times::{self, Before, NONE, New};
use super::timetable::{NO_TIME, Timetable, bits};
use super::{VERSION, lookups, sequences, stations};
use crate::quick::{self, checksum};

const MAGIC: &[u8; 4] = b"RRPU";
// Learning the older trips' days takes some decisions for each
const LOOKUPS_PER_TRIP: u64 = 20;
const TRIP: usize = UPDATE_KINDS + 2;
const FEED: usize = UPDATE_KINDS + 4;
const STATION: usize = UPDATE_KINDS + 5;
const TEXT: usize = UPDATE_KINDS + 6;

const DAY_SECONDS: i32 = 86_400;
/// `PastDays.MAX_KEPT`.
const MAX_KEPT: i32 = 4;
/// Among so many of a feed's patterns one is looked for that takes an older one's place.
const FEED_LISTED: usize = 48;
const TRAITS: usize = 7;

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

/// What the packer knows of the new file, in the numbers of the timetable of both.
#[derive(Default)]
struct Truth {
    new: Timetable,
    /// Whether each old station stays, and the new file's station that took its place, or NONE.
    stays: Vec<bool>,
    successor: Vec<u32>,
    /// Each old station's number in the new file; NONE: gone.
    station: Vec<u32>,
}

/// Rows of up to four numbers that together are a context each.
macro_rules! rows {
    ($(($($number:expr),+)),+ $(,)?) => { [$({
        let given = [$($number as u32),+];
        let mut row = [0; 4];
        row[..given.len()].copy_from_slice(&given);
        row
    }),+] };
}

/// One decision, predicted by such contexts: here, as each would take its code where it is asked.
#[inline(never)]
fn ask<B: Bits>(m: &mut Model<B>, kind: usize, node: u32, bit: u32, rows: &[[u32; 4]], choice: u32) -> u32 {
    let mut contexts = [0; 8];
    for (context, row) in contexts.iter_mut().zip(rows) { *context = context!(row[0], row[1], row[2], row[3]); }
    m.decide(kind, node, bit, &contexts[..rows.len()], choice)
}

fn log(number: u32) -> u32 {
    u32::BITS - number.leading_zeros()
}

impl Truth {
    fn of(old: &Timetable, new: &Timetable) -> Truth {
        let ids: HashMap<Vec<u8>, u32> = new.ids.iter().enumerate().map(|(i, id)| (id.clone(), i as u32)).collect();
        let known: std::collections::HashSet<&Vec<u8>> = old.ids.iter().collect();
        let station: Vec<u32> = old.ids.iter().map(|id| ids.get(id).copied().unwrap_or(NONE)).collect();
        let place = |c: &Timetable, i: usize| (
            f64::from(f32::from_bits(c.latitudes[i])),
            f64::from(f32::from_bits(c.longitudes[i])),
        );
        // A gone station's place is taken by the nearest one within some 100 m that is new, else by the nearest of all
        let mut near: HashMap<(i32, i32), Vec<u32>> = HashMap::new();
        let cell = |(y, x): (f64, f64)| ((y * 50.0) as i32, (x * 50.0) as i32);
        for i in 0..new.ids.len() { near.entry(cell(place(new, i))).or_default().push(i as u32); }
        let successor = (0..old.ids.len()).map(|i| {
            if station[i] != NONE { return NONE; }
            let at = place(old, i);
            let (up, right) = cell(at);
            let mut best = (f64::MAX, NONE);
            for up in up - 1..=up
                + 1 { for right in right - 1..=right + 1 { for &other in near.get(&(up, right)).into_iter().flatten() {
                let (y, x) = place(new, other as usize);
                let (y, x) = ((y - at.0) * 111_320.0, (x - at.1) * 111_320.0 * (at.0.to_radians()).cos());
                let length = (y * y + x * x).sqrt();
                if length > 1500.0 { continue; }
                let score = length + if known.contains(&new.ids[other as usize]) {
                    200.0
                } else { 0.0 } + if new.names[other as usize] == old.names[i] { 0.0 } else { 300.0 };
                if score < best.0 { best = (score, other); }
            } } }
            best.1
        }).collect();
        Truth { new: new.clone(), stays: station.iter().map(|&at| at != NONE).collect(), successor, station }
    }
}

/// A text told after its older version: mostly the byte that comes there after the last ones.
#[inline(never)]
fn text<B: Bits>(m: &mut Model<B>, old: &[u8], truth: &[u8]) -> Vec<u8> {
    let length = m.number(TEXT, truth.len() as u32, &[context!(1)], 0) as usize;
    let mut told: Vec<u8> = Vec::new();
    let (mut at, mut run) = (0, 0u32);
    for i in 0..length {
        let guess = old.get(at).copied().unwrap_or(0);
        let own = truth.get(i).copied().unwrap_or(0);
        let last = told.last().copied().unwrap_or(0);
        let contexts = rows![(run.min(20)), (guess, run.min(3)), (last, guess)];
        let mut byte = guess;
        run += 1;
        if ask(m, TEXT, 40, u32::from(own == guess), &contexts, 0) == 0 {
            byte = m.symbol(TEXT, own.into(), 8, &[context!(guess), context!(last), context!(0)], 1) as u8;
            run = 0;
        }
        told.push(byte);
        at += 1;
        // Where the last bytes were in the older text, if this place no longer fits
        if run == 0 || run == 1 && told.len() >= 6 {
            let last = &told[told.len().saturating_sub(6)..];
            if last.len() == 6 && !old[..at.min(old.len())].ends_with(last)
                && let Some(place) = old.windows(6).position(|six| six == last) { at = place + 6; }
        }
    }
    told
}

/// How many midnights a trip passes until it leaves for the last time, which many days before today are kept.
#[inline(never)]
fn midnights(base: i32, profile: &[i32]) -> i32 {
    let (mut at, mut last) = (base, 0);
    for times in profile.chunks_exact(2) {
        if times[0] != NO_TIME { at += times[0]; }
        if times[1] != NO_TIME { at += times[1]; last = last.max(at); }
    }
    (last / DAY_SECONDS).clamp(0, MAX_KEPT)
}

/// The patterns met so far, each once.
#[derive(Default)]
struct Known {
    patterns: Patterns,
    numbers: Table,
}

impl Known {
    fn number(&mut self, set: &[u64]) -> u16 {
        let number = self.numbers.entry(hash_of(set.len(), |at| set[at]));
        if *number == 0 {
            self.patterns.push(set);
            *number = self.patterns.len() as u32;
        }
        (*number - 1) as u16
    }

    fn find(&self, set: &[u64]) -> Option<u16> {
        self.numbers.get(hash_of(set.len(), |at| set[at])).checked_sub(1).map(|number| number as u16)
    }
}

/// The older file's trips, by sequence as numbered here, then by time.
#[derive(Default)]
struct OldTrips {
    trip: Vec<u32>, // its number there
    sequence: Vec<u32>,
    base: Vec<i32>,
    profile: Vec<u32>,
    days: Vec<u16>, // from today on; NO_PATTERN: none left
}

fn code<B: Bits>(m: &mut Model<B>, old: &Timetable, truth: &Truth, today: i32) -> Timetable {
    let new = &truth.new;
    let today = m.number(TEXT, today as u32, &[context!(2)], 0) as i32;
    let mut c = Timetable { ids: old.ids.clone(), names: old.names.clone(), countries: old.countries.clone(),
        latitudes: old.latitudes.clone(), longitudes: old.longitudes.clone(), change_minutes: old.change_minutes.clone(), check_in_minutes: old.check_in_minutes.clone(),
        ..Default::default() };
    for (block, (before, new)) in c.copied.iter_mut().zip(old.copied.iter().zip(&new.copied)) {
        *block = text(m, before, new);
    }

    // Stations: who stays, and who took the place of the others
    let old_count = old.ids.len();
    let feed_of = |id: &[u8]| id.iter().take_while(|&&byte| byte != b':').fold(0, |hash, &byte| context!(hash, byte));
    let mut places = Places::default();
    places.first(&c, old_count);
    let mut gone = vec![false; old_count];
    let mut history = 0u32;
    for i in 0..old_count {
        let feed = feed_of(&old.ids[i]);
        let stays = ask(
            m,
            STATION,
            1,
            u32::from(truth.stays.get(i) == Some(&true)),
            &rows![(feed), (history & 7), (feed, history & 3)],
            0,
        );
        history = history << 1 | (1 - stays);
        gone[i] = stays == 0;
        if stays == 1 { places.show(i as u32); }
    }
    // The packer's numbers for the new file's stations: old ones that stay, those in the place of others, then those
    // the new sequences come to, then the rest
    let mut number_of = vec![NONE; new.ids.len()];
    let mut added: Vec<u32> = Vec::new(); // the new file's stations that are new
    for (i, &at) in truth.station.iter().enumerate() { if at != NONE { number_of[at as usize] = i as u32; } }
    let add = |c: &mut Timetable, number_of: &mut Vec<u32>, added: &mut Vec<u32>, at: u32| {
        number_of[at as usize] = (old_count + added.len()) as u32;
        added.push(at);
        c.latitudes.push(new.latitudes[at as usize]);
        c.longitudes.push(new.longitudes[at as usize]);
    };
    // each old station's number here, NONE if nothing took its place
    let mut now: Vec<u32> = (0..old_count as u32).collect();
    let mut instead: Vec<u32> = Vec::new(); // of each new station the one whose place it took
    let mut before = 0u32;
    for i in (0..old_count).filter(|&i| gone[i]) {
        let near = places.nearest(i as u32);
        let successor = truth.successor.get(i).copied().unwrap_or(NONE);
        let known = if successor == NONE { NONE } else { number_of[successor as usize] };
        let place = if successor == NONE {
            0
        } else if known == NONE { 1 } else { near.all().iter().position(|&other| other == known).map_or(
            0,
            |place| place as u32 + 2,
        ) };
        let feed = feed_of(&old.ids[i]);
        let answer = m.symbol(
            STATION,
            place,
            3,
            &[context!(1), context!(1, feed), context!(1, before), context!(1, feed, before)],
            1,
        );
        before = answer;
        now[i] = match answer {
            0 => NONE,
            1 => {
                if !B::UNPACKS { add(&mut c, &mut number_of, &mut added, successor); }
                let station = (old_count + instead.len()) as u32;
                places.place(m, &mut c, Some(i as u32), None);
                places.grow();
                places.show(station);
                instead.push(i as u32);
                station
            }
            place => near.get(place as usize - 2).map_or(NONE, |station| station as u32),
        };
    }
    // Those that moved
    if !B::UNPACKS {
        for i in (0..old_count).filter(|&i| !gone[i]) {
            (c.latitudes[i], c.longitudes[i]) = (
                new.latitudes[truth.station[i] as usize],
                new.longitudes[truth.station[i] as usize],
            );
        }
    }
    let mut history = 0u32;
    for i in (0..old_count).filter(|&i| !gone[i]) {
        let moved = (c.latitudes[i], c.longitudes[i]) != (old.latitudes[i], old.longitudes[i]);
        let feed = feed_of(&old.ids[i]);
        let moved = ask(m, STATION, 2, moved.into(), &rows![(2, feed), (2, history & 7), (2, feed, history & 1)], 2);
        history = history << 1 | moved;
        if moved == 1 { places.moved(m, &mut c, i); }
    }

    // Sequences known before, each once, with the stations' numbers now
    // The whole stops as the key: two sequences taken for one would give trips another's times
    let mut table: HashMap<Vec<u32>, u32> = HashMap::new();
    let mut lost: Vec<bool> = Vec::new(); // whether it has a station that is gone for good
    let sequence_now: Vec<u32> = old.sequences.iter().map(|stops| {
        let lost_one = stops.iter().any(|&stop| now[stop as usize] == NONE);
        let stops: Vec<u32> = stops.iter().map(|&stop| if lost_one { stop } else { now[stop as usize] }).collect();
        *table.entry(stops).or_insert_with_key(|stops| {
            c.sequences.push(stops.clone());
            lost.push(lost_one);
            c.sequences.len() as u32 - 1
        })
    }).collect();
    let known_sequences = c.sequences.len();
    let mut new_sequence: Vec<u32> = if B::UNPACKS { Vec::new() } else { new.sequences.iter().map(|stops| {
        let stops: Vec<u32> = stops.iter().map(|&stop| number_of[stop as usize]).collect();
        table.get(&stops).copied().unwrap_or(NONE)
    }).collect() };

    // The feeds' new numbers; those that are gone after them
    let old_feeds = old.sequence_feed.iter().max().map_or(0, |&feed| usize::from(feed) + 1);
    let new_feeds = new.sequence_feed.iter().max().map_or(0, |&feed| usize::from(feed) + 1);
    let feeds = m.count(FEED, new_feeds, &[1], 0);
    let mut feed_now = vec![feeds as u16; old_feeds];
    let mut old_feed = vec![0u16; known_sequences];
    for (i, &sequence) in sequence_now.iter().enumerate() { old_feed[sequence as usize] = old.sequence_feed[i]; }
    let successors =
        if B::UNPACKS { Vec::new() } else { feeds_now(old_feeds, feeds, &old_feed, &new_sequence, &new.sequence_feed) };
    let mut expected = 0;
    for feed in 0..old_feeds {
        let most = successors.get(feed).copied().unwrap_or(0);
        let told = (expected + m.signed(FEED, most as i32 - expected, &[2], 1)).clamp(0, feeds as i32);
        feed_now[feed] = told as u16;
        if (told as usize) < feeds { expected = told + 1; }
    }
    c.sequence_feed = old_feed.iter().map(|&feed| feed_now[usize::from(feed)]).collect();

    // The older file's trips
    let mut keys: Vec<u64> = (0..old.trip_sequence.len()).map(|trip| {
        u64::from(
            sequence_now[old.trip_sequence[trip] as usize]
        ) << 44 | ((old.trip_base[trip] + (1 << 22)) as u64) << 20 | trip as u64
    }).collect();
    keys.sort_unstable();
    let (monday, mut weeks) = days::weeks(m, &new.days, feeds + 1);
    let mut older = Known::default();
    let mut cut = vec![0u32; old.days.len() * (MAX_KEPT as usize + 1)]; // pattern and midnights to a number and 1 more
    let mut trips = OldTrips::default();
    let mut ends = vec![0usize; feeds + 1];
    for key in keys {
        let trip = key as u32 & 0xf_ffff;
        let (at, sequence) = (trip as usize, (key >> 44) as u32);
        let profile = old.trip_profile[at];
        let kept = midnights(old.trip_base[at], &old.profiles[profile as usize]);
        let place = &mut cut[usize::from(old.trip_days[at]) * (MAX_KEPT as usize + 1) + kept as usize];
        if *place == 0 {
            let set = to_set(&old.days[usize::from(old.trip_days[at])], monday, (today - kept).max(monday));
            *place = 1 + if set.is_empty() { u32::from(NO_PATTERN) } else { u32::from(older.number(&set)) };
        }
        let days = (*place - 1) as u16;
        if days != NO_PATTERN {
            let set = older.patterns.get(usize::from(days));
            let end = 64 * set.len() - set[set.len() - 1].leading_zeros() as usize;
            let feed = &mut ends[usize::from(c.sequence_feed[sequence as usize])];
            *feed = (*feed).max(end);
        }
        trips.trip.push(trip);
        trips.sequence.push(sequence);
        trips.base.push(old.trip_base[at]);
        trips.profile.push(profile);
        trips.days.push(days);
    }

    // Who stays, and on which days
    let true_sets: Vec<Set> = new.days.iter().map(|days| to_set(days, monday, i32::MIN)).collect();
    let matched = if B::UNPACKS {
        Vec::new()
    } else { matching(old, new, &trips, &older.patterns, &true_sets, &new_sequence, &c.sequence_feed, &ends) };
    let mut told = Known::default();
    let mut now_days = Now::default();
    let mut kept = vec![false; trips.trip.len()];
    let mut days_known = vec![NO_PATTERN; trips.trip.len()]; // of those that stay, unless they run on others than usual
    let mut listed: Vec<Vec<u16>> = vec![Vec::new(); feeds + 1]; // each feed's patterns, the last used first
    let mut choice = Choice::<TRAITS>::new();
    let (mut told_sequence, mut calm) = (NONE, false);
    let mut calm_before = vec![0u32; feeds + 1]; // whether the feed's last sequences were not, a bit each
    let mut history = 0u32; // of the sequence: whether the last trips stayed, and ran as usual
    let mut recent = vec![0u32; feeds + 1];
    let mut new_before = 0u32;
    for i in 0..trips.trip.len() {
        let sequence = trips.sequence[i];
        if trips.days[i] == NO_PATTERN || lost[sequence as usize] { continue; }
        let feed = usize::from(c.sequence_feed[sequence as usize]);
        let days = trips.days[i];
        let own = matched.get(i).copied().unwrap_or(NONE);
        if sequence != told_sequence {
            // Do all trips with these stops stay, on the usual days?
            told_sequence = sequence;
            history = 0x100;
            let all = trips.sequence[i..].partition_point(|&other| other == sequence);
            let is_calm = !B::UNPACKS && {
                let mut first: Vec<(u16, u16)> = Vec::new();
                (i..i + all).filter(|&i| trips.days[i] != NO_PATTERN).all(|i| matched[i] != NONE && {
                    let own = new.trip_days[matched[i] as usize];
                    match now_days.of(feed, trips.days[i]).first() {
                        Some(&usual) => told.patterns.get(usize::from(usual)) == &true_sets[usize::from(own)][..],
                        None => match first.iter().find(|&&(days, _)| days == trips.days[i]) {
                            Some(&(_, other)) => other == own,
                            None => { first.push((trips.days[i], own)); true }
                        },
                    }
                })
            };
            let size = log(all as u32);
            let contexts = rows![
                (feed), (feed, calm_before[feed] & 7), (feed, calm_before[feed] & 0xff), (feed, size), (feed, days),
                (calm_before[feed] & 7, size),
            ];
            calm = ask(m, TRIP, 3, is_calm.into(), &contexts, calm_before[feed] & 15) == 1;
            calm_before[feed] = calm_before[feed] << 1 | u32::from(!calm);
        }
        let twin = u32::from(i > 0 && trips.sequence[i - 1] == sequence && trips.base[i - 1] == trips.base[i]);
        let contexts = rows![
            (feed), (feed, days), (feed, history & 0x3ff), (sequence), (feed, recent[feed] & 0xff),
            (feed, days, history & 7, twin),
        ];
        let stays = if calm { 1 } else { ask(m, TRIP, 1, u32::from(own != NONE), &contexts, history & 15) };
        history = history << 2 | stays << 1;
        recent[feed] = recent[feed] << 1 | stays;
        if stays == 0 { continue; }
        kept[i] = true;
        let true_set = if B::UNPACKS { &[][..] } else { &true_sets[usize::from(new.trip_days[own as usize])][..] };
        let usual = now_days.of(feed, days).first().copied();
        if let Some(usual) = usual {
            let as_usual = u32::from(!B::UNPACKS && told.patterns.get(usize::from(usual)) == true_set);
            let contexts = rows![
                (feed), (feed, days), (feed, history & 0x3ff), (sequence), (days, history & 15, feed),
                (feed, days, trips.base[i] / 3600),
            ];
            let as_usual = if calm { 1 } else { ask(m, TRIP, 2, as_usual, &contexts, history & 15) };
            history |= as_usual;
            if as_usual == 1 { days_known[i] = usual; }
            continue;
        }
        // The first one with these days: as they were, as one the feed's trains have now, or new ones
        let before_set = older.patterns.get(usize::from(days));
        let end = ends[feed];
        let same = told.find(before_set);
        let mut candidates: Vec<Option<u16>> = vec![None];
        candidates.extend(
            listed[feed].iter().take(FEED_LISTED).filter(|&&other| Some(other) != same).map(|&other| Some(other))
        );
        candidates.push(None);
        let mut traits: Vec<u16> = Vec::with_capacity(TRAITS * candidates.len());
        let last = 64 * before_set.len() - before_set[before_set.len() - 1].leading_zeros() as usize;
        let to_end = ((end - last) / 7).min(7) as u32;
        for (place, candidate) in candidates.iter().enumerate() {
            let special = if place == 0 { 1 } else if candidate.is_none() { 2 } else { 0 };
            let differs = candidate.map_or(4, |other| differ(told.patterns.get(usize::from(other)), before_set, end));
            let near = candidate.map_or(9, |other| {
                let other = told.patterns.get(usize::from(other));
                (0..end).filter(|&day| has(other, day) != has(before_set, day)).take(8).count() as u32
            });
            traits.extend([special | differs << 2 | to_end << 5, special | log(place as u32) << 2 | differs << 5, context!(special, feed, differs) >> HASHED, near | special << 4 | log(place as u32) << 6,
                context!(special, new_before & 15, differs) >> HASHED, context!(
                    feed, special, new_before & 3, near.min(2),
                ) >> HASHED, context!(feed, special, to_end, differs) >> HASHED].map(|number| number as u16));
        }
        let place = if B::UNPACKS { 0 } else if true_set == before_set { 0 } else {
            told.find(true_set).and_then(
                |known| candidates.iter().position(|&candidate| candidate == Some(known))
            ).unwrap_or(candidates.len() - 1)
        };
        let place = choice.choose(m, &traits, place);
        new_before = new_before << 2 | if place == 0 { 1 } else if place + 1 == candidates.len() { 2 } else { 0 };
        let pattern = match candidates[place] {
            Some(known) => known,
            None if place == 0 => told.number(before_set),
            None => {
                let around = Around {
                    feed,
                    first: c.sequences[sequence as usize][0],
                    last: *c.sequences[sequence as usize].last().unwrap(),
                    sequence,
                    ..Default::default()
                };
                let set = weeks.tell(
                    m, &around, &told.patterns, [&listed[feed], &[], &[]], Some((before_set, end)), true_set,
                );
                told.number(&set)
            }
        };
        assert!(
            B::UNPACKS || told.patterns.get(usize::from(pattern)) == true_set,
            "A two patterns with one hash {true_set:?} {:?}",
            told.patterns.get(usize::from(pattern)),
        );
        now_days.add(feed, days, pattern);
        let list = &mut listed[feed];
        list.retain(|&other| other != pattern);
        list.insert(0, pattern);
        days_known[i] = pattern;
        history |= 1;
    }

    // Sequences of another feed now
    let mut has_kept = vec![false; known_sequences];
    for i in 0..kept.len() { has_kept[trips.sequence[i] as usize] |= kept[i]; }
    let mut true_feed = Vec::new(); // of those the new file still has
    if !B::UNPACKS {
        true_feed.clone_from(&c.sequence_feed);
        for (i, &sequence) in new_sequence.iter().enumerate() {
            if sequence != NONE { true_feed[sequence as usize] = new.sequence_feed[i]; }
        }
    }
    for sequence in 0..known_sequences {
        let own = u32::from(!B::UNPACKS && true_feed[sequence] != c.sequence_feed[sequence]);
        if ask(m, FEED, 40, own, &rows![(c.sequence_feed[sequence])], 0) == 1 {
            c.sequence_feed[sequence] =
                m.symbol(FEED, true_feed.get(sequence).map_or(0, |&feed| feed.into()), 8, &[3], 2) as u16;
        }
    }

    // New sequences, those of a feed by their first stations as its known ones come to them
    let mut order: Vec<Vec<u32>> = vec![Vec::new(); feeds]; // the new file's numbers
    let of_feed: Vec<Vec<u32>> = {
        let mut all = vec![Vec::new(); feeds + 1];
        for sequence in 0..known_sequences { all[usize::from(c.sequence_feed[sequence])].push(sequence as u32); }
        all
    };
    let mut met = vec![u32::MAX; old_count + instead.len()];
    let mut reached_of = |feed: usize, sequences: &[Vec<u32>]| -> Vec<u32> {
        let mut reached = Vec::new();
        for &sequence in &of_feed[feed] { for &stop in &sequences[sequence as usize] {
            if std::mem::replace(&mut met[stop as usize], feed as u32) != feed as u32 { reached.push(stop); }
        } }
        reached
    };
    if !B::UNPACKS {
        for feed in 0..feeds {
            let mut waiting: Vec<u32> = (0..new.sequences.len() as u32).filter(
                |&i| new_sequence[i as usize] == NONE && usize::from(new.sequence_feed[i as usize]) == feed
            ).collect();
            // The new file's stations are numbered by their IDs
            waiting.sort_by_key(|&i| &new.sequences[i as usize]);
            let mut back = vec![NONE; old_count + instead.len()];
            for (at, &number) in number_of.iter().enumerate() {
                if number != NONE && (number as usize) < back.len() { back[number as usize] = at as u32; }
            }
            let mut reached: Vec<u32> =
                reached_of(feed, &c.sequences).into_iter().map(|stop| back[stop as usize]).collect();
            let mut is_reached: std::collections::HashSet<u32> = reached.iter().copied().collect();
            let mut next = 0;
            while !waiting.is_empty() {
                if next == reached.len() {
                    let first = new.sequences[waiting[0] as usize][0];
                    is_reached.insert(first);
                    reached.push(first);
                }
                let first = reached[next];
                let (here, rest): (Vec<u32>, Vec<u32>) =
                    waiting.iter().partition(|&&i| new.sequences[i as usize][0] == first);
                waiting = rest;
                for sequence in here {
                    for &stop in &new.sequences[sequence as usize] {
                        if is_reached.insert(stop) { reached.push(stop); }
                        if number_of[stop as usize] == NONE { add(&mut c, &mut number_of, &mut added, stop); }
                    }
                    order[feed].push(sequence);
                }
                next += 1;
            }
        }
        for at in 0..new.ids.len() as u32 {
            if number_of[at as usize] == NONE { add(&mut c, &mut number_of, &mut added, at); }
        }
    }
    met.fill(u32::MAX);
    let mut teller = sequences::Teller::default();
    let placed = old_count + instead.len();
    teller.know(&c, placed);
    let mut reached_of = |feed: usize, sequences: &[Vec<u32>]| -> Vec<u32> {
        let mut reached = Vec::new();
        for &sequence in &of_feed[feed] { for &stop in &sequences[sequence as usize] {
            if std::mem::replace(&mut met[stop as usize], feed as u32) != feed as u32 { reached.push(stop); }
        } }
        reached
    };
    for feed in 0..feeds {
        let count = m.number(FEED, order[feed].len() as u32, &[4], 3) as usize;
        if count == 0 { continue; }
        // Those still used first, as the others are what the new ones are like
        for wanted in [true, false] {
            for &sequence in of_feed[feed].iter().filter(|&&sequence| has_kept[sequence as usize] == wanted) {
                teller.learn(sequence, &c.sequences[sequence as usize]);
            }
        }
        if !of_feed[feed].is_empty() { teller.begin(feed as u16, reached_of(feed, &c.sequences)); }
        for i in 0..count {
            let stops: Vec<u32> = order[feed].get(i).map_or(
                Vec::new(),
                |&sequence| new.sequences[sequence as usize].iter().map(|&stop| number_of[stop as usize]).collect(),
            );
            let number = c.sequences.len();
            let stops = teller.tell(m, &mut c, number, feed as u16, &stops);
            if let Some(&sequence) = order[feed].get(i) { new_sequence[sequence as usize] = number as u32; }
            c.sequences.push(stops);
            c.sequence_feed.push(feed as u16);
        }
    }
    // The stations no train stops at, then what else is told of the new ones
    let mut places = Places::default();
    let so_far = teller.stations();
    drop(teller); // many megabytes each, which the next ones can have
    places.first(&c, so_far);
    let rest = m.number(STATION, (c.latitudes.len() - so_far) as u32, &[3], 3);
    for _ in 0..rest { places.place(m, &mut c, None, None); }
    instead.resize(c.latitudes.len() - old_count, NONE);
    if !B::UNPACKS {
        for i in (0..old_count).filter(|&i| !gone[i]) {
            let at = truth.station[i] as usize;
            (c.names[i], c.countries[i]) = (new.names[at].clone(), new.countries[at].clone());
            (c.change_minutes[i], c.check_in_minutes[i]) = (new.change_minutes[at], new.check_in_minutes[at]);
        }
        for &at in &added {
            let at = at as usize;
            c.ids.push(new.ids[at].clone());
            c.names.push(new.names[at].clone());
            c.countries.push(new.countries[at].clone());
            c.change_minutes.push(new.change_minutes[at]);
            c.check_in_minutes.push(new.check_in_minutes[at]);
        }
    }
    stations::code_new(m, &mut c, old_count, &instead, &gone, old);

    // New trips
    let is_gone: Vec<bool> = (0..kept.len()).map(|i| !kept[i] && trips.days[i] != NO_PATTERN).collect();
    let true_new = if B::UNPACKS { Vec::new() } else { new_trips(new, &trips, &matched, &is_gone, &new_sequence) };
    if !B::UNPACKS {
        c.profiles.clone_from(&new.profiles);
        c.trip_sequence = true_new.iter().map(|trip| trip.sequence).collect();
        c.trip_profile = true_new.iter().map(|trip| trip.profile).collect();
        c.trip_base = true_new.iter().map(|trip| trip.base).collect();
    }
    let before = Before { known_sequences, feeds: c.sequence_feed.clone(), trip_sequence: &trips.sequence, trip_base: &trips.base,
        trip_profile: &trips.profile, profiles: &old.profiles, gone: &is_gone };
    let (made, profiles, numbers) = times::code_new(m, &mut c, &before, &true_new);
    c.profiles = profiles;

    // All trips by sequence and time
    let mut keys: Vec<u64> = Vec::new();
    let mut add = |sequence: u32, base: i32, number: usize| keys.push(
        u64::from(sequence) << 44 | ((base + (1 << 22)) as u64) << 21 | number as u64
    );
    for i in 0..kept.len() { if kept[i] { add(trips.sequence[i], trips.base[i], i); } }
    for (i, trip) in made.iter().enumerate() { add(trip.sequence, trip.base, i | 1 << 20); }
    keys.sort_unstable();
    (c.trip_sequence, c.trip_profile, c.trip_base, c.trip_days) = Default::default();
    let mut was = Was {
        rare: bits(&old.rare, old.event_count()),
        access: [old.no_boarding.clone(), old.no_alighting.clone(), bits(&old.check_in, old.event_count())],
        ..Default::default()
    };
    let mut of =
        Older { patterns: older.patterns, of: Vec::new(), known: Vec::new(), usual: Vec::new(), ends, now: now_days };
    let starts = old.event_starts();
    let mut true_order: Vec<u32> = Vec::new();
    for key in keys {
        let i = key as usize & 0xf_ffff;
        let is_new = key >> 20 & 1 == 1;
        let from = if is_new { made[i].instead } else { i as u32 };
        c.trip_sequence.push((key >> 44) as u32);
        c.trip_base.push((key >> 21 & 0x7f_ffff) as i32 - (1 << 22));
        c.trip_profile.push(if is_new { made[i].profile } else { numbers[trips.profile[i] as usize] });
        let days = if is_new { NO_PATTERN } else { days_known[i] };
        c.trip_days.push(if days == NO_PATTERN { 0 } else { days });
        of.known.push(days != NO_PATTERN);
        of.usual.push(is_new);
        let (old_days, event, quality) = if from == NONE { (NO_PATTERN, NO_EVENT, 0) } else {
            let trip = trips.trip[from as usize] as usize;
            (trips.days[from as usize], starts[trip] as u32, old.trip_quality[trip])
        };
        of.of.push(old_days);
        was.first_event.push(event);
        was.quality.push(quality);
        if !B::UNPACKS { true_order.push(if is_new { made[i].truth } else { matched[i] }); }
    }
    if !B::UNPACKS {
        // What the new file has at these trips and their stops
        let trips: Vec<usize> = true_order.iter().map(|&trip| trip as usize).collect();
        let ordered = with_trips(new, &trips);
        c.unusual = ordered.unusual;
        (c.trip_quality, c.rare, c.no_boarding, c.no_alighting, c.check_in) = (
            ordered.trip_quality, ordered.rare, ordered.no_boarding, ordered.no_alighting, ordered.check_in,
        );
    }
    let mut teller = days::Teller::after(&c, feeds + 1, weeks, monday, &told.patterns, of);
    teller.others(
        m,
        &mut c,
        |trip| if B::UNPACKS { &[][..] } else { &true_sets[usize::from(new.trip_days[true_order[trip] as usize])] },
    );
    teller.finish(m, &mut c, &was);
    stations::unusual(m, &mut c);
    if !B::UNPACKS { return Timetable::default(); }
    drop((teller, was, made, trips, true_sets, told));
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
/// Which feed most of each older one's sequences belong to now, or `feeds`; packing only.
fn feeds_now(old_feeds: usize, feeds: usize, old_feed: &[u16], new_sequence: &[u32], new_feed: &[u16]) -> Vec<usize> {
    let mut votes = vec![0u32; old_feeds * (feeds + 1)];
    for (i, &sequence) in new_sequence.iter().enumerate() {
        if sequence != NONE {
            votes[usize::from(old_feed[sequence as usize]) * (feeds + 1) + usize::from(new_feed[i])] += 1;
        }
    }
    votes.chunks_exact(feeds + 1).map(
        |votes| (0..feeds).rev().filter(|&other| votes[other] > 0).max_by_key(|&other| votes[other]).unwrap_or(feeds)
    ).collect()
}

/// Which trip of the new file each of the older one's is, or NONE; packing only. Of several ones with the same stops
/// and times those whose days changed as those of the others with the same days, then those that share most days.
#[allow(clippy::too_many_arguments)]
fn matching(
    old: &Timetable, new: &Timetable, trips: &OldTrips, older: &Patterns, sets: &[Set], new_sequence: &[u32],
    sequence_feed: &[u16], ends: &[usize],
) -> Vec<u32> {
    let mut at: HashMap<(u32, i32, &[i32]), Vec<u32>> = HashMap::new();
    for trip in 0..new.trip_sequence.len() {
        let sequence = new_sequence[new.trip_sequence[trip] as usize];
        if sequence != NONE {
            at.entry(
                (sequence, new.trip_base[trip], &new.profiles[new.trip_profile[trip] as usize])
            ).or_default().push(trip as u32);
        }
    }
    let mut usual: HashMap<(u16, u16), HashMap<u16, u32>> = HashMap::new();
    let mut matched = Vec::new();
    for round in 0..3 {
        matched = vec![NONE; trips.trip.len()];
        let mut groups: HashMap<(u32, i32, &[i32]), Vec<usize>> = HashMap::new();
        for i in 0..trips.trip.len() {
            if trips.days[i] != NO_PATTERN {
                groups.entry(
                    (trips.sequence[i], trips.base[i], &old.profiles[trips.profile[i] as usize])
                ).or_default().push(i);
            }
        }
        let mut groups: Vec<_> = groups.into_iter().collect();
        groups.sort_by_key(|(_, all)| all[0]);
        for (key, mine) in groups {
            let Some(theirs) = at.get(&key) else { continue };
            let feed = sequence_feed[key.0 as usize];
            let end = ends[usize::from(feed)];
            let mut pairs: Vec<(u32, usize, u32)> = Vec::new();
            for &i in &mine { for &trip in theirs {
                let (before, days) = (trips.days[i], new.trip_days[trip as usize]);
                let (a, b) = (older.get(usize::from(before)), &sets[usize::from(days)]);
                let shared: u32 = a.iter().zip(b.iter()).map(|(a, b)| (a & b).count_ones()).sum();
                let apart: u32 = (0..end.div_ceil(64)).map(
                    |at| (a.get(at).unwrap_or(&0) ^ b.get(at).unwrap_or(&0)).count_ones()
                ).sum();
                let times = if round == 0 {
                    0
                } else { usual.get(&(feed, before)).and_then(|now| now.get(&days)).copied().unwrap_or(0) };
                let most = usual.get(&(feed, before)).and_then(|now| now.values().max()).copied().unwrap_or(0);
                pairs.push(
                    (u32::from(times > 0 && times == most) << 20 | (1000 + shared).saturating_sub(apart), i, trip)
                );
            } }
            pairs.sort_by_key(|&(score, i, trip)| (std::cmp::Reverse(score), i, trip));
            let mut taken = std::collections::HashSet::new();
            for (_, i, trip) in pairs { if matched[i] == NONE && taken.insert(trip) { matched[i] = trip; } }
        }
        usual.clear();
        for i in 0..matched.len() {
            if matched[i] != NONE {
                *usual.entry(
                    (sequence_feed[trips.sequence[i] as usize], trips.days[i])
                ).or_default().entry(new.trip_days[matched[i] as usize]).or_default() += 1;
            }
        }
    }
    matched
}

/// The new file's other trips as [`times::code_new`] wants them; packing only.
fn new_trips(new: &Timetable, trips: &OldTrips, matched: &[u32], gone: &[bool], new_sequence: &[u32]) -> Vec<New> {
    const NEAR_SECONDS: i32 = 30 * 60;
    let mut is_known = vec![false; new.trip_sequence.len()];
    for &trip in matched.iter().filter(|&&trip| trip != NONE) { is_known[trip as usize] = true; }
    let mut left: HashMap<u32, Vec<usize>> = HashMap::new();
    for i in (0..gone.len()).filter(|&i| gone[i]) { left.entry(trips.sequence[i]).or_default().push(i); }
    let mut made: Vec<New> = (0..new.trip_sequence.len()).filter(|&trip| !is_known[trip]).map(|trip| New {
        sequence: new_sequence[
            new.trip_sequence[trip] as usize
        ], base: new.trip_base[trip], profile: new.trip_profile[trip], instead: NONE, truth: trip as u32,
    }).collect();
    made.sort_by_key(|trip| (trip.sequence, trip.base, trip.truth));
    for own in made.chunk_by_mut(|a, b| a.sequence == b.sequence) {
        let Some(left) = left.get(&own[0].sequence) else { continue };
        let mut pairs: Vec<(i32, usize, usize)> = Vec::new();
        for (place, trip) in own.iter().enumerate() { for &i in left {
            let apart = (trip.base - trips.base[i]).abs();
            if apart <= NEAR_SECONDS { pairs.push((apart, place, i)); }
        } }
        pairs.sort_unstable();
        let mut taken = std::collections::HashSet::new();
        for (_, place, i) in pairs {
            if own[place].instead == NONE && !taken.contains(&i) { own[place].instead = i as u32; taken.insert(i); }
        }
    }
    made.sort_by_key(|trip| (trip.sequence, trip.instead, trip.base, trip.truth));
    made
}
