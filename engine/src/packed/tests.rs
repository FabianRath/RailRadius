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
