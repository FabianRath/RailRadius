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
        (1, [34, 172, 69, 89, 63, 50, 121, 122]),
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
