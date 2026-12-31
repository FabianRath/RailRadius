//! The packed timetable file (#486): the browser timetable file of one region coded value by value, each predicted
//! from what is known of the timetable so far, to about half the quick file's size (`quick`). Every part's `code` runs
//! both ways: with a packing [`Model`] it writes its columns, with an unpacking one it fills them in, so the two can't
//! drift apart. [`unpack`] answers what [`quick::unpack`](crate::quick::unpack) answers for the same timetable.
//!
//! The file: magic, the columns' format version and the models' version, a checksum of the unpacked file, how many
//! groups the trips are in,
//! per group where its sequences end, per stream its length, then the streams: the stop sequences with the stations'
//! places, the stations' texts, and each group's times and days.
//!
//! The packer is the server's and the unpacker the browser's: both use nothing but basic `f32` and integer arithmetic,
//! which the native library and WebAssembly round alike. The checksum tells if they ever did not. Damaged bytes can
//! send the unpacker on for ever, so the page checks the file's hash first, every model gives up after far more
//! decisions than its bytes can hold, and what costs more than a decision each is bounded where it grows.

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

use std::collections::VecDeque;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Condvar, Mutex, MutexGuard, PoisonError};
use std::thread;

use coder::{Bits, LEAST_LINE_BITS, MOST_LINE_BITS, Model, Pack, Unpack};
use timetable::Timetable;

use crate::data_file::FORMAT_VERSION;
use crate::quick::{self, checksum};

/// Each part numbers its kinds of values from its first one on.
const STATION_KINDS: usize = 0;
const SEQUENCE_KINDS: usize = 16;
const TIME_KINDS: usize = 24;
const DAY_KINDS: usize = 40;
const PLACE_KINDS: usize = 56;
// An update is one model: these lie beside those of the parts it takes
const UPDATE_KINDS: usize = 33;

const MAGIC: &[u8; 4] = b"RRPK";
// Raised with every change of a model or of the head: the server and the page's unpacker must have the same, and a page
// with another one takes the quick file. A test holds the fixture's packed bytes to it
const MODELS_VERSION: u32 = 2;
const VERSION: u32 = (FORMAT_VERSION as u32) << 8 | MODELS_VERSION;
const NUMBER_BYTES: usize = 4;
// Magic, version, checksum and the first number
const HEAD_BYTES: usize = 20;
// In the head's first number, above the number of groups: some trips run every day, for want of a calendar
const EVERY_DAY_BIT: u32 = 1 << 16;
const DAMAGED: &str = "The packed file is damaged";

/// Times and days are told apart for groups of feeds, so that threads can unpack them side by side: a feed's trips tell
/// little about another's. So many groups at most, and none with fewer events than this but the only one.
const GROUPS: usize = 5;
const GROUP_EVENTS: usize = 400_000;
const STACK_BYTES: usize = 1 << 20;
// How often a model may look its table up before it takes its bytes for damaged: a timetable takes some 15 a byte
const LEAST_LOOKUPS: u64 = 100_000;
const LOOKUPS_PER_BYTE: u64 = 200;

/// The streams before the groups' ones.
const SEQUENCES: usize = 0;
const STATIONS: usize = 1;
const SHARED_STREAMS: usize = 2;

#[derive(Clone, Copy)]
enum Part {
    Sequences,
    Stations,
    Times,
    Days,
}

fn code<B: Bits>(part: Part, model: &mut Model<B>, c: &mut Timetable) {
    match part {
        Part::Sequences => sequences::code(model, c, &mut |_, _| ()),
        Part::Stations => stations::code(model, c),
        Part::Times => times::code(model, c),
        Part::Days => days::code(model, c),
    }
}

fn pack_part(part: Part, c: &Timetable) -> Vec<u8> {
    let mut model = Model::with_lines(Pack::default(), line_bits(c));
    code(part, &mut model, &mut c.clone());
    std::mem::take(&mut model.end).finish()
}

/// How large a table packs the timetable well: a line for every four stops, about.
fn line_bits(c: &Timetable) -> u32 {
    (usize::BITS - c.event_count().leading_zeros()).saturating_sub(2).clamp(LEAST_LINE_BITS, MOST_LINE_BITS)
}

/// Where the groups' sequences end, so that all are done as early as can be: a group begins once its sequences are
/// told, which takes a stop of them about as long as three quarters of an event.
fn group_ends(c: &Timetable) -> Vec<usize> {
    let mut events = vec![0usize; c.sequences.len()];
    for &sequence in &c.trip_sequence {
        events[sequence as usize] += c.sequences[sequence as usize].len();
    }
    let all: usize = events.iter().sum();
    let groups = (all / GROUP_EVENTS).clamp(1, GROUPS);
    let telling = |stops: usize| stops * 3 / 4;
    // Groups of whole feeds with at most so many events each, telling included
    let split = |most: usize| {
        let mut ends = Vec::new();
        let (mut sum, mut stops) = (0, 0);
        for (i, events) in events.iter().enumerate() {
            stops += c.sequences[i].len();
            if sum > 0 && sum + events + telling(stops) > most && c.sequence_feed[i] != c.sequence_feed[i - 1] {
                ends.push(i);
                sum = 0;
            }
            sum += events;
        }
        ends.push(c.sequences.len());
        ends
    };
    let done_last = |ends: &Vec<usize>| {
        let mut from = 0;
        ends.iter().map(|&end| {
            let start = std::mem::replace(&mut from, end);
            events[start..end].iter().sum::<usize>() + telling(c.sequences[..end].iter().map(Vec::len).sum())
        }).max()
    };
    (0..=200).map(|i| split(all / 200 * i + 1)).filter(|ends| ends.len() <= groups).min_by_key(done_last)
        .unwrap_or_else(|| vec![c.sequences.len()])
}

/// The packed file of the browser timetable file, made on so many threads.
pub fn pack(file: &[u8], threads: usize) -> Result<Vec<u8>, String> {
    let mut c = order::packed(Timetable::read(file)?)?;
    // What unpacking must answer: what the quick file unpacks to, the file with the places on the grid. The unpacker
    // numbers trips and stations itself, and the server's journeys count on the file's numbers
    let expected = quick::unpack(&quick::pack(file)?)?;
    if order::into_file(c.clone())? != expected {
        return Err("The file's order is not the one of its content".to_string());
    }
    let every_day = c.mark_every_day();
    let ends = group_ends(&c);
    let mut from = 0;
    let groups: Vec<Timetable> = ends.iter().map(|&end| {
        let part = group(&c, from..end);
        from = end;
        part
    }).collect();
    let jobs: Vec<(Part, &Timetable)> = [(Part::Sequences, &c), (Part::Stations, &c)].into_iter()
        .chain(groups.iter().flat_map(|group| [(Part::Times, group), (Part::Days, group)]))
        .collect();
    let streams = on_threads(&jobs, threads);

    let first = (ends.len() as u32) << 8 | line_bits(&c) | if every_day { EVERY_DAY_BIT } else { 0 };
    let heads = ends.iter().zip(&groups).map(|(&end, group)| (end as u32) << 8 | line_bits(group));
    let lengths = streams.iter().map(|stream| stream.len() as u32);
    let mut packed = [&MAGIC[..], &VERSION.to_le_bytes(), &checksum(&expected)].concat();
    packed.extend([first].into_iter().chain(heads).chain(lengths).flat_map(u32::to_le_bytes));
    streams.iter().for_each(|stream| packed.extend_from_slice(stream));
    Ok(packed)
}

/// The trips of these sequences, numbered from 0 within them.
fn group(c: &Timetable, sequences: std::ops::Range<usize>) -> Timetable {
    let trips: Vec<usize> = (0..c.trip_sequence.len())
        .filter(|&trip| sequences.contains(&(c.trip_sequence[trip] as usize)))
        .collect();
    order::with_trips(c, &trips)
}

/// Each job's stream, in the jobs' order.
fn on_threads(jobs: &[(Part, &Timetable)], threads: usize) -> Vec<Vec<u8>> {
    let next = AtomicUsize::new(0);
    let streams: Vec<Mutex<Vec<u8>>> = jobs.iter().map(|_| Mutex::default()).collect();
    let work = || loop {
        let job = next.fetch_add(1, Ordering::Relaxed);
        let Some(&(part, c)) = jobs.get(job) else { return };
        *lock(&streams[job]) = pack_part(part, c);
    };
    thread::scope(|scope| {
        for _ in 1..threads {
            scope.spawn(work);
        }
        work();
    });
    streams.into_iter().map(|stream| stream.into_inner().unwrap_or_else(PoisonError::into_inner)).collect()
}

/// A packed file's parts.
struct Streams<'a> {
    every_day: bool,
    checksum: &'a [u8],
    /// How large the tables are for the shared streams, then for each group's.
    bits: Vec<u32>,
    ends: Vec<usize>,
    all: Vec<&'a [u8]>,
}

impl<'a> Streams<'a> {
    fn of(file: &'a [u8]) -> Result<Streams<'a>, String> {
        let number = |at: usize| {
            let bytes = file.get(at..at + NUMBER_BYTES).and_then(|bytes| bytes.try_into().ok());
            bytes.map(u32::from_le_bytes).ok_or(DAMAGED)
        };
        if file.get(..MAGIC.len()) != Some(&MAGIC[..]) || number(MAGIC.len())? != VERSION {
            return Err("No packed timetable file of this format".to_string());
        }
        let checksum = file.get(8..16).ok_or(DAMAGED)?;
        let first = number(16)?;
        let groups = (first >> 8 & 0xff) as usize;
        if !(1..=GROUPS).contains(&groups) {
            return Err(DAMAGED.to_string());
        }
        let mut at = HEAD_BYTES;
        let mut next = || {
            at += NUMBER_BYTES;
            number(at - NUMBER_BYTES)
        };
        let mut bits = vec![first & 0xff];
        let mut ends = Vec::new();
        for _ in 0..groups {
            let head = next()?;
            bits.push(head & 0xff);
            ends.push((head >> 8) as usize);
        }
        let lengths = (0..SHARED_STREAMS + 2 * groups).map(|_| next()).collect::<Result<Vec<_>, _>>()?;
        if bits.iter().any(|bits| !(LEAST_LINE_BITS..=MOST_LINE_BITS).contains(bits)) {
            return Err(DAMAGED.to_string());
        }
        let all = lengths.iter().map(|&length| {
            let from = at;
            at = at.checked_add(length as usize).ok_or(DAMAGED)?;
            file.get(from..at).ok_or(DAMAGED)
        }).collect::<Result<_, _>>()?;
        Ok(Streams { every_day: first & EVERY_DAY_BIT != 0, checksum, bits, ends, all })
    }
}

/// How often a model may look its table up for a stream of so many bytes before it takes them for damaged.
fn lookups(bytes: usize) -> u64 {
    LEAST_LOOKUPS + LOOKUPS_PER_BYTE * bytes as u64
}

fn unpack_part(part: Part, bytes: &[u8], c: &mut Timetable, line_bits: u32) {
    let mut model = Model::with_lines(Unpack::new(bytes), line_bits);
    model.give_up_after(lookups(bytes.len()));
    code(part, &mut model, c);
}

/// The browser timetable file of the packed file, unpacked on so many threads, the calling one among them.
pub fn unpack(file: &[u8], threads: usize) -> Result<Vec<u8>, String> {
    let Streams { every_day, checksum: expected, bits, ends, all } = Streams::of(file)?;
    let range = |group: usize| if group == 0 { 0 } else { ends[group - 1] }..ends[group];
    // A job is a group's number, or the number after all groups for the stations
    let queue = Queue::default();
    let done: Vec<Mutex<Timetable>> = (0..=ends.len()).map(|_| Mutex::default()).collect();
    let work = || {
        while let Some((job, mut c)) = queue.next() {
            if job == ends.len() {
                unpack_part(Part::Stations, all[STATIONS], &mut c, bits[0]);
            } else {
                let stream = SHARED_STREAMS + 2 * job;
                unpack_part(Part::Times, all[stream], &mut c, bits[1 + job]);
                unpack_part(Part::Days, all[stream + 1], &mut c, bits[1 + job]);
            }
            *lock(&done[job]) = c;
        }
    };
    let sequences = thread::scope(|scope| {
        for _ in 1..threads.min(done.len()) {
            // Without a thread the others take its jobs
            let _ = thread::Builder::new().stack_size(STACK_BYTES).spawn_scoped(scope, work);
        }
        let filling = Filling(&queue);
        // A group can begin as soon as its sequences are there
        let mut c = Timetable::default();
        let mut group = 0;
        let mut model = Model::with_lines(Unpack::new(all[SEQUENCES]), bits[0]);
        model.give_up_after(lookups(all[SEQUENCES].len()));
        sequences::code(&mut model, &mut c, &mut |c, told| {
            while ends.get(group) == Some(&told) {
                queue.add(group, c.with_sequences(range(group)));
                group += 1;
            }
        });
        let count = c.sequences.len();
        queue.add(ends.len(), c);
        drop(filling);
        work();
        count
    });
    if ends.last() != Some(&sequences) || !ends.is_sorted() {
        return Err(DAMAGED.to_string());
    }
    let mut done = done.into_iter().map(|part| part.into_inner().unwrap_or_else(PoisonError::into_inner));
    let groups: Vec<Timetable> = done.by_ref().take(ends.len()).collect();
    let mut c = done.next().unwrap_or_default();
    for (group, part) in groups.into_iter().enumerate() {
        c.append(part, range(group).start);
    }
    if every_day {
        c.unmark_every_day();
    }
    let unpacked = order::into_file(c)?;
    if checksum(&unpacked) != expected {
        return Err(DAMAGED.to_string());
    }
    Ok(unpacked)
}

/// What waits for a thread: the job's number and what is known of its timetable.
#[derive(Default)]
struct Queue {
    // And whether no more come
    jobs: Mutex<(VecDeque<(usize, Timetable)>, bool)>,
    changed: Condvar,
}

impl Queue {
    fn add(&self, job: usize, c: Timetable) {
        lock(&self.jobs).0.push_back((job, c));
        self.changed.notify_one();
    }

    fn next(&self) -> Option<(usize, Timetable)> {
        let mut jobs = lock(&self.jobs);
        while jobs.0.is_empty() && !jobs.1 {
            jobs = self.changed.wait(jobs).unwrap_or_else(PoisonError::into_inner);
        }
        jobs.0.pop_front()
    }
}

/// While it lives more jobs may come. A panic of the thread that adds them, over damaged bytes, ends it too: the others
/// would wait for ever.
struct Filling<'a>(&'a Queue);

impl Drop for Filling<'_> {
    fn drop(&mut self) {
        lock(&self.0.jobs).1 = true;
        self.0.changed.notify_all();
    }
}

fn lock<T>(shared: &Mutex<T>) -> MutexGuard<'_, T> {
    shared.lock().unwrap_or_else(PoisonError::into_inner)
}
