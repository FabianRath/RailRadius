use std::panic::{AssertUnwindSafe, catch_unwind};

use super::*;
use crate::quick::tests::timetable;

/// The quick tests' timetable, its trips in the order of their content.
fn file() -> Vec<u8> {
    order::into_file(Timetable::read(&timetable(48.25)).unwrap()).unwrap()
}

#[test]
fn a_packed_file_unpacks_to_what_the_quick_file_unpacks_to() {
    let file = file();
    let packed = pack(&file, 2).unwrap();
    let quick = quick::unpack(&quick::pack(&file).unwrap()).unwrap();
    for threads in [1, 4] {
        assert_eq!(unpack(&packed, threads).unwrap(), quick);
    }
}

// A page's unpacker may be older than the server's packer, and reads nonsense from a file of other models
#[test]
fn a_change_of_the_models_raises_their_version() {
    let packed = pack(&file(), 1).unwrap();
    assert_eq!(
        (MODELS_VERSION, checksum(&packed)),
        (2, [73, 32, 155, 10, 44, 102, 208, 21]),
        "raise MODELS_VERSION, then note the new checksum here",
    );
}

#[test]
fn the_order_of_stations_and_trips_is_restored_from_their_content() {
    let file = file();
    let timetable = Timetable::read(&file).unwrap();
    let trips: Vec<usize> = (0..timetable.trip_sequence.len()).rev().collect();
    let mut shuffled = order::with_trips(&timetable, &trips);
    order::move_stations(&mut shuffled, &[2, 0, 1]);
    assert_eq!(order::into_file(shuffled).unwrap(), file);
}

#[test]
fn a_file_in_another_order_is_not_packed() {
    let timetable = Timetable::read(&file()).unwrap();
    let trips: Vec<usize> = (0..timetable.trip_sequence.len()).rev().collect();
    let shuffled = order::write(order::with_trips(&timetable, &trips)).unwrap();
    assert_eq!(pack(&shuffled, 1).err(), Some("The file's order is not the one of its content".to_string()));
}

// The page checks the file's hash first; past it, damage must end in an error or a panic, not go on for ever
#[test]
fn a_damaged_file_ends_the_unpacker() {
    let packed = pack(&file(), 1).unwrap();
    for length in (0..packed.len()).step_by(5) {
        assert!(unpack(&packed[..length], 1).is_err(), "cut at {length}");
    }
    // On several threads, too, where those that wait for work must end as well
    for (at, threads) in (0..packed.len()).step_by(5).map(|at| (at, 1 + at % 2)) {
        let mut damaged = packed.clone();
        damaged[at] ^= 0x10;
        let unpacked = catch_unwind(AssertUnwindSafe(|| unpack(&damaged, threads)));
        if let Ok(Ok(unpacked)) = unpacked {
            assert_eq!(unpacked, unpack(&packed, 1).unwrap(), "changed at {at}, {threads} threads");
        }
    }
}

/// The quick tests' timetable with its first station elsewhere, in the order of its content: a newer version.
fn newer_file() -> Vec<u8> {
    order::into_file(Timetable::read(&timetable(48.5)).unwrap()).unwrap()
}

#[test]
fn an_update_makes_the_newer_file_of_the_older_one() {
    let (old, new) = (file(), newer_file());
    let quick = |file: &[u8]| quick::unpack(&quick::pack(file).unwrap()).unwrap();
    let update = update::make(&old, &new, 20_000).unwrap();
    assert_eq!(update::apply(&quick(&old), &update).unwrap(), quick(&new));
}

#[test]
fn an_update_is_not_applied_to_another_file() {
    let update = update::make(&file(), &newer_file(), 20_000).unwrap();
    assert_eq!(update::apply(&newer_file(), &update).err(), Some("The update is of another file".to_string()));
}

#[test]
fn a_damaged_update_ends() {
    let old = file();
    let update = update::make(&old, &newer_file(), 20_000).unwrap();
    for length in 0..update.len() {
        assert!(catch_unwind(AssertUnwindSafe(|| update::apply(&old, &update[..length]))).is_ok_and(|r| r.is_err())
            || length > 24, "cut at {length}");
    }
    for at in 0..update.len() {
        let mut damaged = update.clone();
        damaged[at] ^= 0x10;
        let applied = catch_unwind(AssertUnwindSafe(|| update::apply(&old, &damaged)));
        if let Ok(Ok(new)) = applied {
            assert_eq!(new, update::apply(&old, &update).unwrap(), "changed at {at}");
        }
    }
}

// From this day on the fixture's days count, a Monday
const FIRST_WORD: i32 = 320;
const TODAY: i32 = FIRST_WORD * 64;

/// A browser timetable file of these stations, `(ID, latitude)`, and trips, `(stops, first departure, minutes per leg,
/// days of the first eight weeks)`.
fn built(stations: &[(&str, f32)], trips: &[(&[&str], i32, i32, u64)]) -> Vec<u8> {
    let mut c = Timetable::default();
    for &(id, latitude) in stations {
        c.ids.push(format!("x:{id}").into_bytes());
        c.names.push(format!("{id}-town").into_bytes());
        c.countries.push(b"AT".to_vec());
        c.latitudes.push(quick::places::on_grid(latitude).to_bits());
        c.longitudes.push(quick::places::on_grid(16.25).to_bits());
        c.change_minutes.push(3);
        c.check_in_minutes.push(0);
    }
    for &(stops, departure, minutes, days) in trips {
        let station = |id: &&str| stations.iter().position(|station| station.0 == *id).unwrap() as u32;
        let mut profile = vec![timetable::NO_TIME, 0];
        for _ in 1..stops.len() {
            profile.extend([60 * minutes, 60]);
        }
        *profile.last_mut().unwrap() = timetable::NO_TIME;
        // Each stop sequence once, as in a file
        let sequence: Vec<u32> = stops.iter().map(station).collect();
        let known = c.sequences.iter().position(|known| *known == sequence);
        c.trip_sequence.push(known.unwrap_or(c.sequences.len()) as u32);
        if known.is_none() {
            c.sequences.push(sequence);
            c.sequence_feed.push(0);
        }
        c.trip_profile.push(c.profiles.len() as u32);
        c.profiles.push(profile);
        c.trip_base.push(departure * 60);
        c.trip_days.push(c.days.len() as u16);
        c.days.push(timetable::Days { first_word: FIRST_WORD, words: vec![days], every_day: false });
        c.trip_quality.push(0);
    }
    order::into_file(c).unwrap()
}

/// Two versions of one railway. From the first to the second: station N is new and G is gone, C got the ID C2, the
/// sequence to G is gone and one to N is new, a train is added, one runs on other days and one takes longer.
fn two_versions() -> (Vec<u8>, Vec<u8>) {
    let (daily, workdays) = (0x00ff_ffff_ffff_ffff, 0x001f_3e7c_f9f3_e7cf);
    let line: &[&str] = &["A", "B", "C"];
    let older = built(
        &[("A", 48.0), ("B", 48.1), ("C", 48.2), ("D", 48.3), ("G", 48.9)],
        &[
            (line, 480, 10, daily),
            (line, 540, 10, daily),
            (&["B", "D"], 600, 7, daily),
            (&["A", "G"], 660, 30, workdays),
        ],
    );
    let renamed: &[&str] = &["A", "B", "C2"];
    let newer = built(
        &[("A", 48.0), ("B", 48.1), ("C2", 48.2001), ("D", 48.3), ("N", 47.5)],
        &[
            (renamed, 480, 10, daily),
            (renamed, 540, 12, daily),
            (renamed, 720, 10, daily),
            (&["B", "D"], 600, 7, workdays),
            (&["B", "N"], 615, 20, daily),
        ],
    );
    (older, newer)
}

#[test]
fn an_update_carries_new_gone_and_changed_stations_and_trips_both_ways() {
    let (older, newer) = two_versions();
    let quick = |file: &[u8]| quick::unpack(&quick::pack(file).unwrap()).unwrap();
    for (from, to) in [(&older, &newer), (&newer, &older)] {
        let update = update::make(from, to, TODAY).unwrap();
        assert_eq!(update::apply(&quick(from), &update).unwrap(), quick(to));
    }
}
