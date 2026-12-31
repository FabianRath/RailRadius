//! The day patterns, in the order the trips' blocks number them: each one's first word as the difference to the last
//! one's, how many words it has and whether it is every day, then all the words.

use super::{Numbers, raw, zigzag};
use crate::blocks::{BlockReader, BlockWriter, VarInts, unzigzag};

const WORD_BYTES: usize = 8;

pub(crate) struct Pattern<'a> {
    pub(crate) first_word: i32,
    pub(crate) words: &'a [u8],
    pub(crate) every_day: bool,
}

/// `order` are the patterns of the file in the order the quick file numbers them.
pub(super) fn pack(blocks: &[&[u8]], order: &[u32], out: &mut BlockWriter) -> Result<(), String> {
    let patterns = read(blocks)?;
    if patterns.len() != order.len() {
        return Err("A day pattern no trip runs on".to_string());
    }
    let (mut firsts, mut counts, mut words) = (Numbers::default(), Numbers::default(), Vec::new());
    let mut before = 0i32;
    for &number in order {
        let pattern = patterns.get(number as usize).ok_or("A trip names unknown days")?;
        firsts.put(zigzag(pattern.first_word.wrapping_sub(before)));
        before = pattern.first_word;
        counts.put(((pattern.words.len() / WORD_BYTES) as u64) << 1 | u64::from(pattern.every_day));
        words.extend_from_slice(pattern.words);
    }
    out.bytes(&firsts.0);
    out.bytes(&counts.0);
    out.bytes(&words);
    Ok(())
}

/// Fills the day patterns' blocks, each pattern at the number the unpacked file gives it.
pub(super) fn unpack(reader: &mut BlockReader, numbers: &[u32], blocks: &mut [Vec<u8>]) -> Result<(), String> {
    let mut firsts = VarInts::new(reader.bytes()?);
    let mut counts = VarInts::new(reader.bytes()?);
    let mut words = reader.bytes()?;
    let mut patterns: Vec<Option<Pattern>> = numbers.iter().map(|_| None).collect();
    let mut first_word = 0i32;
    for &number in numbers {
        first_word = first_word.wrapping_add(unzigzag(firsts.next()?));
        let code = counts.next()?;
        let length = usize::try_from(code >> 1).ok().and_then(|count| count.checked_mul(WORD_BYTES));
        let (own, rest) = length.and_then(|length| words.split_at_checked(length)).ok_or("The days end early")?;
        words = rest;
        let place = patterns.get_mut(number as usize).ok_or("A trip names unknown days")?;
        *place = Some(Pattern { first_word, words: own, every_day: code & 1 != 0 });
    }
    firsts.check_all_read()?;
    counts.check_all_read()?;
    if !words.is_empty() {
        return Err("Days left".to_string());
    }
    write(&patterns.into_iter().flatten().collect::<Vec<_>>(), blocks);
    Ok(())
}

pub(crate) fn read<'a>(blocks: &[&'a [u8]]) -> Result<Vec<Pattern<'a>>, String> {
    let mut firsts = VarInts::new(blocks[raw::FIRST_WORDS]);
    let mut counts = VarInts::new(blocks[raw::WORD_COUNTS]);
    let mut words = blocks[raw::WORDS];
    let mut every_day = VarInts::new(blocks[raw::EVERY_DAY]);
    let mut next_every_day = None;
    let mut patterns = Vec::new();
    while firsts.has_next() {
        if next_every_day.is_none() && every_day.has_next() {
            next_every_day = Some(every_day.next()?);
        }
        let first_word = unzigzag(firsts.next()?);
        let (own, rest) = words.split_at_checked(counts.next()? as usize * WORD_BYTES).ok_or("The days end early")?;
        words = rest;
        let every_day = next_every_day.take_if(|number| *number == patterns.len() as u64).is_some();
        patterns.push(Pattern { first_word, words: own, every_day });
    }
    Ok(patterns)
}

pub(crate) fn write(patterns: &[Pattern], blocks: &mut [Vec<u8>]) {
    let (mut firsts, mut counts, mut every_day) = (Numbers::default(), Numbers::default(), Numbers::default());
    for (number, pattern) in patterns.iter().enumerate() {
        firsts.put(zigzag(pattern.first_word));
        counts.put((pattern.words.len() / WORD_BYTES) as u64);
        if pattern.every_day {
            every_day.put(number as u64);
        }
    }
    blocks[raw::FIRST_WORDS] = firsts.0;
    blocks[raw::WORD_COUNTS] = counts.0;
    blocks[raw::WORDS] = patterns.iter().flat_map(|pattern| pattern.words).copied().collect();
    blocks[raw::EVERY_DAY] = every_day.0;
}
