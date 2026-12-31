//! The events that are marked as ones where nobody may board or leave. A trip mostly
//! marks the same stops as the last one of its sequence, so only the events that differ from that are told, sequence by
//! sequence, each as the distance to the one before.

use super::trips::Sequences;
use super::{Numbers, raw};
use crate::blocks::{BlockReader, BlockWriter, VarInts};

pub(super) fn pack(blocks: &[&[u8]], sequences: &Sequences, out: &mut BlockWriter) -> Result<(), String> {
    for column in [raw::NO_BOARDING, raw::NO_ALIGHTING] {
        let words: Vec<u64> = blocks[column].as_chunks().0.iter().map(|&word| u64::from_le_bytes(word)).collect();
        let (mut distances, mut before) = (Numbers::default(), 0);
        let (mut told, mut last) = (0, 0u128);
        for (_, own, first) in sequences.grouped() {
            let marks = own.clone().enumerate()
                .fold(0u128, |marks, (stop, event)| marks | u128::from(is_set(&words, event)) << stop);
            let changed = marks ^ if first { 0 } else { last };
            for stop in (0..own.len()).filter(|stop| changed >> stop & 1 != 0) {
                distances.put((told + stop - before) as u64);
                before = told + stop;
            }
            (told, last) = (told + own.len(), marks);
        }
        out.bytes(&distances.0);
    }
    Ok(())
}

pub(super) fn unpack(reader: &mut BlockReader, sequences: &Sequences, blocks: &mut [Vec<u8>]) -> Result<(), String> {
    let events = sequences.event_count();
    for index in [raw::NO_BOARDING, raw::NO_ALIGHTING] {
        let mut distances = VarInts::new(reader.bytes()?);
        let mut words = vec![0u64; events.div_ceil(64)];
        // The next event told to differ, as the sequences count them
        let mut at = 0u64;
        let mut next = |from: u64| -> Result<u64, String> {
            if !distances.has_next() {
                return Ok(u64::MAX);
            }
            Ok(from.saturating_add(distances.next()?))
        };
        at = next(at)?;
        let (mut told, mut last) = (0u64, 0u128);
        for (_, own, first) in sequences.grouped() {
            let mut marks = if first { 0 } else { last };
            while at < told + own.len() as u64 {
                marks ^= 1 << at.checked_sub(told).ok_or("Marks of events out of order")?;
                at = next(at)?;
            }
            for (stop, event) in own.clone().enumerate() {
                words[event / 64] |= u64::from(marks >> stop & 1 != 0) << (event % 64);
            }
            (told, last) = (told + own.len() as u64, marks);
        }
        if at != u64::MAX {
            return Err("Marks of events beyond the trips".to_string());
        }
        blocks[index] = words.iter().flat_map(|word| word.to_le_bytes()).collect();
    }
    Ok(())
}

fn is_set(words: &[u64], event: usize) -> bool {
    words.get(event / 64).is_some_and(|word| word >> (event % 64) & 1 != 0)
}
