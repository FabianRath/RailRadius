//! A text of an update, told after its older version.

use super::*;

/// A text told after its older version: mostly the byte that comes there after the last ones.
#[inline(never)]
pub(super) fn text<B: Bits>(m: &mut Model<B>, old: &[u8], truth: &[u8]) -> Vec<u8> {
    let length = m.number(TEXT, truth.len() as u32, &[context!(1)], 0) as usize;
    let mut told: Vec<u8> = Vec::new();
    let (mut at, mut run) = (0, 0u32);
    for i in 0..length {
        let guess = old.get(at).copied().unwrap_or(0);
        let own = truth.get(i).copied().unwrap_or(0);
        let last = told.last().copied().unwrap_or(0);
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
        if run == 0 || run == 1 && told.len() >= 6 {
            let last = &told[told.len().saturating_sub(6)..];
            if last.len() == 6 && !old[..at.min(old.len())].ends_with(last)
                && let Some(place) = old.windows(6).position(|six| six == last) { at = place + 6; }
        }
    }
    told
}
