//! A text of an update, told after its older version.

use super::*;

// How many bytes find the place again in the older text
const ANCHOR: usize = 6;

/// A text told after its older version: mostly the byte that comes there after the last ones.
#[inline(never)]
pub(super) fn text<B: Bits>(m: &mut Model<B>, old: &[u8], truth: &[u8]) -> Vec<u8> {
    let length = m.number(TEXT, truth.len() as u32, &[context!(1)], 0) as usize;
    let mut told: Vec<u8> = Vec::new();
    // The place in the older text, and how many bytes came as expected
    let (mut at, mut run) = (0, 0u32);
    for i in 0..length {
        let guess = old.get(at).copied().unwrap_or(0);
        let own = truth.get(i).copied().unwrap_or(0);
        let last = told.last().copied().unwrap_or(0);
        // A copy goes on the longer it has gone; where it breaks off depends on what is copied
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
        if (run == 0 || run == 1) && told.len() >= ANCHOR {
            let last = &told[told.len() - ANCHOR..];
            if !old[..at.min(old.len())].ends_with(last)
                && let Some(place) = old.windows(ANCHOR).position(|window| window == last)
            {
                at = place + ANCHOR;
            }
        }
    }
    told
}
