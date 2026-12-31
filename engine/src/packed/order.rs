//! The two orders of a timetable: the one the models pack it in, where trips and sequences that are alike follow each
//! other, and the one the browser timetable file has, which [`into_file`] restores from the values alone (Java's
//! `ContentOrder`; `data_file`).

use std::cmp::Ordering;
use std::collections::HashMap;
use std::hash::Hash;

use super::timetable::{COPIED, Days, NO_TIME, Timetable, bits, without_end_zeros};
use crate::blocks::BlockWriter;
use crate::data_file::FORMAT_VERSION;
use crate::quick::{self, Numbers, raw, zigzag};

const COORDINATE_BYTES: usize = 4;
const NO_LEG_SECONDS: i32 = -1;

/// The timetable as the models pack it: sequences feed by feed, all of a feed that begin at one station together, the
/// trips by sequence and time, stations numbered as the sequences first use them.
pub fn packed(mut c: Timetable) -> Result<Timetable, String> {
    c.even_out_profiles()?;
    c.sequence_feed = feeds(&c);
    let sequences = sequence_order(&c);
    let mut trips: Vec<usize> = (0..c.trip_sequence.len()).collect();
    let mut rank = vec![0; c.sequences.len()];
    for (place, &sequence) in sequences.iter().enumerate() {
        rank[sequence] = place;
    }
    // Trips that leave together by their times: the models take no time to be below the one before's
    trips.sort_by_key(|&trip| {
        let sequence = c.trip_sequence[trip] as usize;
        (rank[sequence], c.trip_base[trip], &c.profiles[c.trip_profile[trip] as usize])
    });
    let ordered = with_trips(&c, &trips);
    Ok(with_stations_in_order(ordered))
}

/// Each sequence's feed: the source that most of its stations' IDs begin with, numbered from 0 without gaps.
pub fn feeds(c: &Timetable) -> Vec<u16> {
    let source = |id: &Vec<u8>| id.iter().position(|&byte| byte == b':').map_or(0, |colon| colon);
    let mut sources: Vec<&[u8]> = c.ids.iter().map(|id| &id[..source(id)]).collect();
    sources.sort_unstable();
    sources.dedup();
    let of_station: Vec<usize> =
        c.ids.iter().map(|id| sources.binary_search(&&id[..source(id)]).unwrap_or(0)).collect();
    let mut count = vec![0; sources.len()];
    let mut most: Vec<usize> = c.sequences.iter().map(|stops| {
        stops.iter().for_each(|&station| count[of_station[station as usize]] += 1);
        let best = stops.iter().map(|&station| of_station[station as usize]).max_by_key(|&feed| count[feed]);
        stops.iter().for_each(|&station| count[of_station[station as usize]] = 0);
        best.unwrap_or(0)
    }).collect();
    let mut used = most.clone();
    used.sort_unstable();
    used.dedup();
    most.iter_mut().for_each(|feed| *feed = used.binary_search(feed).unwrap_or(0));
    most.into_iter().map(|feed| feed as u16).collect()
}

/// Feed by feed, the sequences in the order the models tell them: all that begin at one station together, the stations
/// in the order the feed's sequences come to them. The stations' numbers are those of the IDs' order.
fn sequence_order(c: &Timetable) -> Vec<usize> {
    let mut sorted: Vec<usize> = (0..c.sequences.len()).collect();
    sorted.sort_by_key(|&sequence| (c.sequence_feed[sequence], &c.sequences[sequence]));
    let mut order = Vec::with_capacity(sorted.len());
    let mut reached_by = vec![u16::MAX; c.ids.len()];
    for of_feed in sorted.chunk_by(|&a, &b| c.sequence_feed[a] == c.sequence_feed[b]) {
        let feed = c.sequence_feed[of_feed[0]];
        let first_stop = |sequence: &usize| c.sequences[*sequence][0];
        let mut reached: Vec<u32> = Vec::new();
        let mut next = 0;
        let mut reach = |reached: &mut Vec<u32>, station: u32| {
            if std::mem::replace(&mut reached_by[station as usize], feed) != feed {
                reached.push(station);
            }
        };
        for &seed in of_feed {
            reach(&mut reached, first_stop(&seed));
            while next < reached.len() {
                let station = reached[next];
                let from = of_feed.partition_point(|sequence| first_stop(sequence) < station);
                for &sequence in of_feed[from..].iter().take_while(|sequence| first_stop(sequence) == station) {
                    order.push(sequence);
                    for &stop in &c.sequences[sequence] {
                        reach(&mut reached, stop);
                    }
                }
                next += 1;
            }
        }
    }
    order
}

/// The same timetable with its trips in this order: sequences, profiles and day patterns numbered as first used, and
/// everything given per trip or per event moved along.
pub fn with_trips(c: &Timetable, order: &[usize]) -> Timetable {
    let starts = c.event_starts();
    let mut out = Timetable {
        copied: c.copied.clone(),
        ids: c.ids.clone(),
        names: c.names.clone(),
        countries: c.countries.clone(),
        latitudes: c.latitudes.clone(),
        longitudes: c.longitudes.clone(),
        change_minutes: c.change_minutes.clone(),
        check_in_minutes: c.check_in_minutes.clone(),
        ..Timetable::default()
    };
    let mut sequences = Renumbering::new(c.sequences.len());
    let mut profiles = Renumbering::new(c.profiles.len());
    let mut patterns = Renumbering::new(c.days.len());
    let events = c.event_count();
    let (rare, check_in) = (bits(&c.rare, events), bits(&c.check_in, events));
    let is = |words: &[u64], event: usize| words.get(event / 64).is_some_and(|word| word >> (event % 64) & 1 == 1);
    out.no_boarding = vec![0; events.div_ceil(64)];
    out.no_alighting = vec![0; events.div_ceil(64)];
    let mut event = 0;
    // Each old trip's new number, where it is among them
    let mut new_trip = vec![None; c.trip_sequence.len()];
    for (new, &trip) in order.iter().enumerate() {
        new_trip[trip] = Some(new as u32);
        let sequence = c.trip_sequence[trip] as usize;
        let number = sequences.number(sequence, || {
            out.sequences.push(c.sequences[sequence].clone());
            out.sequence_feed.push(c.sequence_feed[sequence]);
        });
        out.trip_sequence.push(number);
        let profile = c.trip_profile[trip] as usize;
        out.trip_profile.push(profiles.number(profile, || out.profiles.push(c.profiles[profile].clone())));
        let days = usize::from(c.trip_days[trip]);
        out.trip_days.push(patterns.number(days, || out.days.push(c.days[days].clone())) as u16);
        out.trip_base.push(c.trip_base[trip]);
        out.trip_quality.push(c.trip_quality[trip]);
        for from in starts[trip]..starts[trip + 1] {
            if is(&rare, from) {
                out.rare.push(event);
            }
            if is(&check_in, from) {
                out.check_in.push(event);
            }
            let at = event as usize;
            out.no_boarding[at / 64] |= u64::from(is(&c.no_boarding, from)) << (at % 64);
            out.no_alighting[at / 64] |= u64::from(is(&c.no_alighting, from)) << (at % 64);
            event += 1;
        }
    }
    without_end_zeros(&mut out.no_boarding);
    without_end_zeros(&mut out.no_alighting);
    out.unusual = c.unusual.iter()
        .filter_map(|&(trip, place, time)| Some((new_trip[trip as usize]?, place, time)))
        .collect();
    out.unusual.sort_unstable();
    out
}

/// New numbers, given out from 0 as old ones are first asked for.
struct Renumbering {
    new: Vec<u32>,
    next: u32,
}

impl Renumbering {
    fn new(count: usize) -> Self {
        Renumbering { new: vec![u32::MAX; count], next: 0 }
    }

    /// The old one's new number; `first` is called when it gets it.
    fn number(&mut self, old: usize, first: impl FnOnce()) -> u32 {
        if self.new[old] == u32::MAX {
            self.new[old] = self.next;
            self.next += 1;
            first();
        }
        self.new[old]
    }
}

/// The same timetable with its stations numbered as the sequences first use them, those of none at the end.
fn with_stations_in_order(mut c: Timetable) -> Timetable {
    let mut used = Renumbering::new(c.ids.len());
    let mut order = Vec::with_capacity(c.ids.len());
    for station in c.sequences.iter().flatten().map(|&station| station as usize).chain(0..c.ids.len()) {
        used.number(station, || order.push(station));
    }
    move_stations(&mut c, &order);
    c
}

/// Puts the stations in this order, the old number of each new one, and renames them in the sequences.
pub fn move_stations(c: &mut Timetable, order: &[usize]) {
    fn moved<T: Clone>(all: &[T], order: &[usize]) -> Vec<T> {
        order.iter().map(|&old| all[old].clone()).collect()
    }
    let mut new = vec![0; order.len()];
    for (number, &old) in order.iter().enumerate() {
        new[old] = number as u32;
    }
    c.ids = moved(&c.ids, order);
    c.names = moved(&c.names, order);
    c.countries = moved(&c.countries, order);
    c.latitudes = moved(&c.latitudes, order);
    c.longitudes = moved(&c.longitudes, order);
    c.change_minutes = moved(&c.change_minutes, order);
    c.check_in_minutes = moved(&c.check_in_minutes, order);
    for station in c.sequences.iter_mut().flatten() {
        *station = new[*station as usize];
    }
}

/// The browser timetable file of the unpacked timetable, in whatever order its stations and trips are.
pub fn into_file(mut c: Timetable) -> Result<Vec<u8>, String> {
    c.restore_profiles()?;
    let mut by_id: Vec<usize> = (0..c.ids.len()).collect();
    by_id.sort_unstable_by(|&a, &b| c.ids[a].cmp(&c.ids[b]));
    move_stations(&mut c, &by_id);
    let trips = content_order(&c);
    let ordered = with_trips(&c, &trips);
    write(ordered)
}

/// The trips by the first of these that differs: their stations, a trip that ends first before; arrival and departure
/// of stop after stop, none before every time; the quality byte; where one may not board, then not leave, one that may
/// first; their days, the one first that runs on the first day only one of the two has.
fn content_order(c: &Timetable) -> Vec<usize> {
    let starts = c.event_starts();
    let mut order: Vec<usize> = (0..c.trip_sequence.len()).collect();
    order.sort_unstable_by(|&a, &b| {
        let stations = |trip: usize| &c.sequences[c.trip_sequence[trip] as usize];
        stations(a).cmp(stations(b))
            .then_with(|| times(c, a).cmp(times(c, b)))
            .then_with(|| c.trip_quality[a].cmp(&c.trip_quality[b]))
            .then_with(|| closed(&starts, &c.no_boarding, a).cmp(closed(&starts, &c.no_boarding, b)))
            .then_with(|| closed(&starts, &c.no_alighting, a).cmp(closed(&starts, &c.no_alighting, b)))
            .then_with(|| first_to_run(&c.days[usize::from(c.trip_days[a])], &c.days[usize::from(c.trip_days[b])]))
    });
    order
}

/// Stop by stop whether the trip's event has its bit in the words.
fn closed<'a>(starts: &[usize], words: &'a [u64], trip: usize) -> impl Iterator<Item = bool> + 'a {
    (starts[trip]..starts[trip + 1])
        .map(|event| words.get(event / 64).is_some_and(|word| word >> (event % 64) & 1 == 1))
}

/// The trip's arrivals and departures, stop by stop, in seconds.
fn times(c: &Timetable, trip: usize) -> impl Iterator<Item = i32> + '_ {
    let mut at = c.trip_base[trip];
    c.profiles[c.trip_profile[trip] as usize].iter().map(move |&difference| {
        if difference == NO_TIME {
            return NO_LEG_SECONDS;
        }
        at = at.wrapping_add(difference);
        at
    })
}

/// Java's `ServiceDays.compareFirstToRun`.
fn first_to_run(a: &Days, b: &Days) -> Ordering {
    if a.every_day || b.every_day {
        return b.every_day.cmp(&a.every_day);
    }
    let word = |days: &Days, at: i32| {
        usize::try_from(at - days.first_word).ok().and_then(|at| days.words.get(at)).copied().unwrap_or(0)
    };
    let end = |days: &Days| days.first_word + days.words.len() as i32;
    (a.first_word.min(b.first_word)..end(a).max(end(b)))
        .map(|at| (word(a, at), word(a, at) ^ word(b, at)))
        .find(|&(_, differ)| differ != 0)
        .map_or(Ordering::Equal, |(own, differ)| {
            if own >> differ.trailing_zeros() & 1 == 1 { Ordering::Less } else { Ordering::Greater }
        })
}

/// Numbers equal values alike, from 0, as first met: their number each and the distinct ones.
fn distinct<T: Hash + Eq>(values: &[T]) -> (Vec<u32>, Vec<&T>) {
    let mut numbers = HashMap::new();
    let mut all = Vec::new();
    let of = values.iter().map(|value| {
        *numbers.entry(value).or_insert_with(|| {
            all.push(value);
            all.len() as u32 - 1
        })
    }).collect();
    (of, all)
}

/// The file's blocks as Java's `BrowserDataFile` writes them, for a timetable whose stations and trips are in the
/// file's order.
pub fn write(c: Timetable) -> Result<Vec<u8>, String> {
    let mut blocks: [Vec<u8>; raw::COUNT] = std::array::from_fn(|_| Vec::new());
    for (&index, block) in COPIED.iter().zip(&c.copied) {
        blocks[index] = block.clone();
    }
    write_stations(&c, &mut blocks);
    write_trips(&c, &mut blocks)?;
    let mut out = BlockWriter::new(FORMAT_VERSION);
    for (index, block) in blocks.iter().enumerate() {
        if raw::LONGS.contains(&index) { out.longs(block) } else { out.bytes(block) }
    }
    Ok(out.finish())
}

fn write_stations(c: &Timetable, blocks: &mut [Vec<u8>]) {
    let (mut shared, mut rests) = (Numbers::default(), Vec::new());
    let mut before: &[u8] = &[];
    for id in &c.ids {
        let mut length = before.iter().zip(id).take_while(|(a, b)| a == b).count();
        // Not up to inside a character
        while length > 0 && length < id.len() && id[length] & 0xC0 == 0x80 {
            length -= 1;
        }
        shared.put(length as u64);
        rests.extend_from_slice(&id[length..]);
        rests.push(0);
        before = id;
    }
    (blocks[raw::ID_SHARED], blocks[raw::ID_RESTS]) = (shared.0, rests);
    let texts = |texts: &[Vec<u8>]| texts.iter().flat_map(|text| text.iter().copied().chain([0])).collect();
    (blocks[raw::NAMES], blocks[raw::COUNTRIES]) = (texts(&c.names), texts(&c.countries));
    // The lowest bytes of all stations first
    let planes = |bits: &[u32]| {
        (0..COORDINATE_BYTES).flat_map(|byte| bits.iter().map(move |bits| (bits >> (8 * byte)) as u8)).collect()
    };
    (blocks[raw::LATITUDES], blocks[raw::LONGITUDES]) = (planes(&c.latitudes), planes(&c.longitudes));
    blocks[raw::CHANGE_MINUTES] = c.change_minutes.clone();
    blocks[raw::CHECK_IN_MINUTES] = c.check_in_minutes.clone();
}

fn write_trips(c: &Timetable, blocks: &mut [Vec<u8>]) -> Result<(), String> {
    let mut stop_counts = Numbers::default();
    c.sequences.iter().for_each(|stops| stop_counts.put(stops.len() as u64));
    blocks[raw::STOP_COUNTS] = stop_counts.0;
    blocks[raw::STATION_CODES] = station_codes(c);
    let (mut codes, mut next) = (Numbers::default(), 0);
    for &sequence in &c.trip_sequence {
        codes.put(if sequence == next { 0 } else { u64::from(next - sequence) });
        next += u32::from(sequence == next);
    }
    blocks[raw::TRIP_SEQUENCE] = codes.0;

    let trips = quick::trips::Sequences::read(
        &blocks[raw::STOP_COUNTS], &blocks[raw::STATION_CODES], &blocks[raw::ID_SHARED], &blocks[raw::TRIP_SEQUENCE])?;
    let (profile_of, profiles) = distinct(&c.profiles);
    let mut times = quick::profiles::Times::new();
    for profile in profiles {
        times.values.extend_from_slice(profile);
        times.close()?;
    }
    let trip_profile: Vec<u32> = c.trip_profile.iter().map(|&profile| profile_of[profile as usize]).collect();
    blocks[raw::PROFILE_CODES] = trips.write_profiles(&times, &trip_profile, blocks);
    blocks[raw::TRIP_BASE] = quick::trips::base_differences(&c.trip_base);

    let (pattern_of, patterns) = distinct(&c.days);
    let trip_days: Vec<u32> = c.trip_days.iter().map(|&days| pattern_of[usize::from(days)]).collect();
    let numbers = quick::trips::write_days(&trip_days, patterns.len() as u32, blocks)?;
    let mut in_file = vec![None; patterns.len()];
    for (pattern, &number) in patterns.iter().zip(&numbers) {
        in_file[number as usize] = Some(*pattern);
    }
    let words: Vec<Vec<u8>> =
        in_file.iter().flatten().map(|days| days.words.iter().flat_map(|word| word.to_le_bytes()).collect()).collect();
    let written: Vec<quick::days::Pattern> = in_file.iter().flatten().zip(&words)
        .map(|(days, words)| quick::days::Pattern { first_word: days.first_word, words, every_day: days.every_day })
        .collect();
    quick::days::write(&written, blocks);

    let events = c.event_count();
    for (index, words) in [(raw::NO_BOARDING, &c.no_boarding), (raw::NO_ALIGHTING, &c.no_alighting)] {
        let mut words = words.clone();
        words.resize(events.div_ceil(64), 0);
        blocks[index] = words.iter().flat_map(|word| word.to_le_bytes()).collect();
    }
    blocks[raw::QUALITY] = c.trip_quality.clone();
    for (index, events) in [(raw::RARE, &c.rare), (raw::CHECK_IN, &c.check_in)] {
        let (mut distances, mut before) = (Numbers::default(), 0);
        for &event in events {
            distances.put(u64::from(event - before));
            before = event;
        }
        blocks[index] = distances.0;
    }
    Ok(())
}

/// Each stop's station by its place among the neighbours of the one before: those it was next to so far, in the order
/// met. Else their count plus the zigzag difference to the one before. The reverse of `data_file::sequence_stations`.
fn station_codes(c: &Timetable) -> Vec<u8> {
    let mut codes = Numbers::default();
    let mut neighbours = vec![Vec::<u32>::new(); c.ids.len()];
    let mut before = 0u32;
    for &station in c.sequences.iter().flatten() {
        let known = &mut neighbours[before as usize];
        if let Some(place) = known.iter().position(|&other| other == station) {
            codes.put(place as u64);
        } else {
            codes.put(known.len() as u64 + zigzag(station as i32 - before as i32));
            known.push(station);
            let back = &mut neighbours[station as usize];
            if !back.contains(&before) {
                back.push(before);
            }
        }
        before = station;
    }
    codes.0
}
