//! What the passes of a search share.

pub const NO_RIDE: u32 = u32::MAX;

/// The trips are cut into parts of this many, so that threads can each work on the trips of some: a multiple of 64,
/// for the words of bits per trip.
pub const PART_TRIPS: usize = if cfg!(test) { 64 } else { 1 << 12 };
pub const PART_WORDS: usize = PART_TRIPS / 64;

// The days settled along a trip are so many steps: the stop a step begins at and the days from there on. A step not in
// use begins after every stop
pub const SETTLED_STEPS: usize = 3;
pub const UNUSED: u8 = u8::MAX;

/// The days of the last step that begins at or before the stop.
#[inline(always)]
pub fn last_step<const N: usize>(stops: &[u8; N], days: &[u64; N], stop: usize) -> u64 {
    let mut found = 0;
    for i in 0..N {
        if usize::from(stops[i]) <= stop {
            found = days[i];
        }
    }
    found
}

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

pub fn unset(words: &mut [u64], index: usize) {
    words[index / 64] &= !(1 << (index % 64));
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
