//! A trip's first time, and whether the sequence has another trip.

use super::*;

impl<'a> Trips<'a> {
    /// The next trip's first time, or none after the last one. `gone` is when the trips that an update takes away
    /// leave there.
    pub(super) fn base<B: Bits>(
        &mut self, m: &mut Model<B>, base: Option<i32>, leaving: &[u64], gone: &[u64],
    ) -> Option<i32> {
        let i = self.bases.len();
        let before = self.bases.last().copied().unwrap_or(-1);
        let gap = if i > 1 { before - self.bases[i - 2] } else { -1 };
        let gap2 = if i > 2 { self.bases[i - 2] - self.bases[i - 3] } else { -1 };
        let feed = self.feed as i32;
        let hour = before / HOUR;
        // The next departures of other trains the same way
        let next = leaving.partition_point(|&time| time as i32 <= before);
        if i > 0 {
            let few = i.min(5) as i32;
            let rows = [[hour, 0, 0, 0], [few, gap, 0, 0], [hour, gap, 0, 0]];
            if !ask(m, MORE, 1 + i.min(20) as u32, base.is_some(), &rows, i.min(20) as u32) { return None; }
        }
        let base = base.unwrap_or(0);
        if i > 0 || !gone.is_empty() {
            // By halves, as the times are sorted: damaged bytes can make a sequence of very many trips
            let in_an_hour = self.bases.get(self.bases.partition_point(|&time| time <= before - HOUR));
            let hourly = in_an_hour.map_or(NO_TIME, |&time| time + HOUR);
            let known = |n: usize| leaving.get(next + n).map_or(NO_TIME, |&time| time as i32);
            let mut asks = Asks::from(0);
            let next_gone = gone.iter().filter(|&&time| time as i32 > before).take(if i == 0 { 6 } else { 2 });
            for &time in next_gone { asks.add(time as i32 - before, 10); }
            let times = [before, hourly, before + gap.max(0), before + gap2.max(0), known(0), known(1), known(2),
                before + HOUR / 2, before + 2 * HOUR, known(3)];
            let times = times.into_iter().enumerate().take(if i == 0 { 0 } else { usize::MAX });
            for (source, time) in times { asks.add(time.saturating_sub(before), source); }
            let few = i.min(5) as i32;
            let whole = (self.whole & 3) as i32;
            for asked in 0..asks.count.min(if gone.is_empty() { 2 } else { 4 } * MOST_ASKED) {
                let (after, votes) = (asks.times[asked], asks.votes[asked] as i32);
                let guess = before + after;
                let at = leaving[next..].partition_point(|&time| (time as i32) < guess);
                let is_known = i32::from(leaving.get(next + at) == Some(&(guess as u64)));
                let rank = votes.trailing_zeros();
                let rows = [[at.min(9) as i32, is_known, rank as i32, 0], [votes, whole, few, 0],
                    [feed, after, hour, 0], [gap, gap2, after, 0]];
                let choice = (votes & 0x7f | is_known << 7) as u32;
                if ask(m, BASE, 1 + rank, guess == base, &rows, choice) { return Some(guess); }
            }
        }
        Some(self.new_base(m, base, before, gap, leaving))
    }

    /// A first time by its digits, where the departures of other trains tell how likely each half is.
    pub(super) fn new_base<B: Bits>(&self, m: &mut Model<B>, base: i32, before: i32, gap: i32, leaving: &[u64]) -> i32 {
        let i = self.bases.len();
        let place = self.legs.first().copied().unwrap_or(NONE) as i32;
        let few = |count: usize| count.min(3) + usize::from(count > 7) + usize::from(count > 20);
        let mut of_hour = [0u32; 61];
        for &time in leaving.iter().take(200) { of_hour[(time / 60 % 60) as usize + 1] += 1; }
        for minute in 0..60 { of_hour[minute + 1] += of_hour[minute]; }
        let mut start = 0; // of the span it is in, seconds
        let mut units = [(base / HOUR, HOUR), (base / 60 % 60, 60)].into_iter();
        if i > 0 {
            // The hour by how many it is after the last trip's
            units.next();
            start = before / HOUR * HOUR;
            loop {
                let from = leaving.partition_point(|&other| (other as i32) <= before.max(start - 1));
                let others = leaving.partition_point(|&other| (other as i32) < start + HOUR) - from;
                let passed = (start - before / HOUR * HOUR) / HOUR;
                let others = few(others) as i32;
                let rows = [[before / 60 % 60, 0, 0, passed], [others, leaving.is_empty().into(), 0, passed],
                    [start, 0, 0, 0], [gap / 600, 0, 0, passed]];
                if ask(m, BASE_NEW, passed.min(20) as u32, base < start + HOUR, &rows, others as u32) { break; }
                start += HOUR;
            }
        }
        for (part, unit) in units {
            let mut read = 1u32;
            let mut from = 0;
            for digit in [32, 16, 8, 4, 2, 1] {
                let middle = start + (from + digit) * unit;
                let end = start + if unit == 60 { (from + 2 * digit).min(60) } else { from + 2 * digit } * unit;
                let place_of = |time: i32| leaving.partition_point(|&other| (other as i32) < time.max(before + 1));
                let at = place_of(middle);
                let (low, high) = (few(at - place_of(start + from * unit)), few(place_of(end) - at));
                let hourly = if unit == 60 {
                    let of = |minute: i32| of_hour[minute.min(60) as usize];
                    let at = of(from + digit);
                    few((at - of(from)) as usize) * 6 + few((of(from + 2 * digit) - at) as usize)
                } else { 0 };
                let bit = if middle <= before { 1 } else if unit == 60 && from + digit > 59 { 0 } else {
                    let is_minute = i32::from(unit == 60);
                    let (low, high, node) = (low as i32, high as i32, read as i32 + 64 * is_minute);
                    let rows = [[low, high, 0, node], [low * 6 + high, hourly as i32, digit, unit],
                        [before / unit % 60, i32::from(i > 0), 0, node], [place, 0, 0, node]];
                    let node = 21 + read.ilog2() as i32 + 6 * is_minute;
                    let choice = low * 6 + high + 128 - 64 * is_minute;
                    ask(m, BASE_NEW, node as u32, part & digit != 0, &rows, choice as u32).into()
                };
                read = read << 1 | bit;
                from += digit * bit as i32;
            }
            start += from * unit;
        }
        if self.unit == 60 { return start; }
        let rows = [[1, 0, 0, 0], [1, self.feed as i32, 0, 0], [place, 0, 0, 0], [before % 60, i32::from(i > 0), 0, 0]];
        start + number(m, BASE_NEW, base % 60, &rows, 255)
    }
}
