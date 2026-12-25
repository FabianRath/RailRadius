//! What the passes of a search share.

pub const NO_RIDE: u32 = u32::MAX;

/// The trips are cut into parts of this many, so that threads can each work on the trips of some: a multiple of 64,
/// for the words of bits per trip.
pub const PART_TRIPS: usize = if cfg!(test) { 64 } else { 1 << 12 };
pub const PART_WORDS: usize = PART_TRIPS / 64;

/// Room for one more element at least, in small steps: doubling a large array would leave as much unused as used.
#[inline(always)]
pub fn make_room<T>(values: &mut Vec<T>) {
    if values.len() == values.capacity() {
        values.reserve_exact((values.len() / GROWTH_DIVISOR).max(LEAST_GROWTH));
    }
}

const GROWTH_DIVISOR: usize = 2;
const LEAST_GROWTH: usize = 64;

pub fn set(words: &mut [u64], index: usize) {
    words[index / 64] |= 1 << (index % 64);
}

#[inline(always)]
pub fn is_set(words: &[u64], index: usize) -> bool {
    words[index / 64] >> (index % 64) & 1 != 0
}

/// The indexes of the bits set in a word, given its place among its words.
#[inline(always)]
pub fn bits_of(word: usize, mut bits: u64) -> impl Iterator<Item = usize> {
    std::iter::from_fn(move || {
        let bit = (bits != 0).then(|| word * 64 + bits.trailing_zeros() as usize);
        bits &= bits.wrapping_sub(1);
        bit
    })
}
