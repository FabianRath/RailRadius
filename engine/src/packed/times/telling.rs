//! A trip's times: as many legs as are surely as expected in one decision, else leg by leg, its run and its dwell.

use super::*;

impl<'a> Trips<'a> {
    /// The trip's times, into `offsets`.
    pub(super) fn times<B: Bits>(&mut self, m: &mut Model<B>, base: i32, known: &mut Known) {
        let last = self.legs.len();
        // Like the trip that came after such a one as the last one, else like that one
        let similar = self.recent.iter().position(|profile| Some(profile) == self.after.first()).unwrap_or(0);
        let mut w = Walk {
            stop: 0, at: 0, train: None, similar, before: NO_PAIR,
            tied: self.bases.last() == Some(&base), orders: [0; 2], history: 0, pace: 1.0,
        };
        let turns = similar > 0;
        let mut path = std::mem::take(&mut self.path);
        let mut missed = 0;
        while w.stop < last {
            // As far as all agree, in one decision
            path.clear();
            let mut to = w;
            let mut sources = 0;
            let mut hits = true;
            let mut guess = self.guess(&to, base, known);
            while guess.sure(&to, known) {
                path.push((to, guess));
                if !B::UNPACKS && hits { hits = self.true_pair(to.stop) == guess.expected; }
                self.set(&to, guess.expected);
                sources |= !guess.missing & 3;
                self.slots[to.stop] = guess.slot;
                to = self.walk(&to, &guess, guess.expected, known);
                if to.stop == last { break; }
                guess = self.guess(&to, base, known);
            }
            let mut failed = false;
            if !path.is_empty() {
                failed = !self.all(m, &path, to.stop, hits, sources | u32::from(turns) << 9, missed);
                if failed {
                    (w, guess) = path[self.first_miss(m, &path, sources)];
                    missed = (missed + 1).min(3);
                } else {
                    for (w, guess) in &path { known.count(guess.pattern(w), true); }
                    w = to;
                }
                if w.stop == last { break; }
            }
            // A leg by itself
            let truth = if B::UNPACKS { NO_PAIR } else { self.true_pair(w.stop) };
            let took = self.leg(m, truth, &w, &guess, failed, known);
            if took != guess.expected { missed = (missed + 1).min(3); }
            self.set(&w, took);
            self.slots[w.stop] = guess.slot;
            self.note(&mut w, base, &guess, took, known);
            w = self.walk(&w, &guess, took, known);
        }
        self.path = path;
        self.whole = self.whole << 1 | u32::from(missed > 0);
    }

    /// Keeps what a leg told by itself took.
    pub(super) fn note(&self, w: &mut Walk, base: i32, guess: &Guess, took: Pair, known: &mut Known) {
        let pattern = guess.pattern(w);
        known.count(pattern, took == guess.expected);
        let leg = self.legs[w.stop] as usize;
        let ends = known.net.ends[leg];
        if guess.missing >> (SOURCES - 1) & 1 == 1 {
            let length = known.length(ends);
            let typical = known.typical(self.feed, length);
            w.pace += ((took.0 as f32 + 20.0) / (typical + 20.0) - w.pace).clamp(-1.0, 1.0) * 0.3;
            known.took(self.feed, length, took.0);
        }
        known.remember(self.places[w.stop], base + w.at, w.orders, took);
        known.of_leg[leg] = packed(took);
        if let Some(&next) = self.legs.get(w.stop + 1) {
            known.before_leg[next as usize] = took.1.max(0) as u32 + 1;
        }
    }

    /// Whether the trip runs as expected on all legs of the path.
    pub(super) fn all<B: Bits>(&self, m: &mut Model<B>, path: &[(Walk, Guess)], to: usize, hits: bool, sources: u32,
                    missed: u32) -> bool {
        let from = path[0].0.stop;
        let ends = to == self.legs.len();
        let length = (path.len() as u32).ilog2();
        let tied = u32::from(path[0].0.tied);
        let few = (sources | missed << 2 | tied << 4 | length.min(7) << 5 | u32::from(ends) << 8) as i32;
        let rows = [[self.feed as i32, few & !12, 0, 0], [few & 0x31f, self.whole as i32 & 7, 0, 0],
            [self.stops[from] as i32, self.stops[to] as i32, self.stops.len() as i32, 0]];
        ask(m, ALL, 1 + u32::from(ends), hits, &rows, few as u32)
    }

    /// Which leg of the path is the first one that is not as expected, by halves.
    pub(super) fn first_miss<B: Bits>(&self, m: &mut Model<B>, path: &[(Walk, Guess)], sources: u32) -> usize {
        let (mut from, mut to) = (0, path.len());
        let misses = |(w, guess): &(Walk, Guess)| self.true_pair(w.stop) != guess.expected;
        let first = if B::UNPACKS { 0 } else { path.iter().position(misses).unwrap_or(0) };
        while to - from > 1 {
            let middle = (from + to) / 2;
            let length = (to - from) as i32;
            let rows = [[length, 0, 0, 0], [self.places[path[from].0.stop] as i32, length, 0, 0],
                [i32::from(from == 0), i32::from(to == path.len()), length, 0]];
            let later = ask(m, ALL, 3 + length.min(20) as u32, first >= middle, &rows, sources);
            if later { from = middle } else { to = middle }
        }
        from
    }

    /// What one leg takes. failed: whether it is known to be another than expected.
    #[allow(clippy::too_many_arguments)]
    pub(super) fn leg<B: Bits>(&self, m: &mut Model<B>, truth: Pair, w: &Walk, guess: &Guess, failed: bool,
                    known: &Known) -> Pair {
        let leg = self.legs[w.stop];
        let next = self.legs.get(w.stop + 1).copied();
        let (from, to) = known.net.ends[leg as usize];
        let place = self.places[w.stop];
        let Guess { pairs, expected, votes, .. } = guess;
        let (expected, votes) = (*expected, *votes);
        if expected.0 != NO_TIME && !failed {
            let (run, dwell) = expected;
            let (rest, minutes) = (dwell | run % 60 << 16, run / 60);
            let (place, votes) = (place as i32, votes as i32);
            let rows = [
                [0, 0, rest, minutes],
                [votes, guess.missing as i32, 0, w.tied.into()],
                [place, votes, 0, w.tied.into()],
                [place, context!(w.before.0, w.before.1) as i32, rest, minutes],
            ];
            if ask(m, LEG, 1 + u32::from(w.tied), truth == expected, &rows, votes as u32) { return expected; }
        }
        let least = self.least(w, known);
        let run = self.run(m, truth.0, w, guess, failed, known, least.0);
        let Some(next) = next else { return (run, 0) };
        let same_run = run == expected.0;
        let mut asks = Asks::from(if run == least.0 { least.1 } else { NO_TIME });
        asks.add(expected.1, 0);
        for wanted in [true, false] {
            for (i, pair) in pairs.iter().enumerate().filter(|(_, pair)| (pair.0 == run) == wanted) {
                asks.add(pair.1, if wanted { 1 } else { 2 } + usize::from(i > SIMILAR) * 2);
            }
        }
        asks.add(known.before_leg[next as usize] as i32 - 1, 5);
        // As much later as before than the trip it follows
        let its = pairs[SIMILAR];
        if its.0 != NO_TIME && its.1 != NO_TIME { asks.add(its.0 + its.1 - run, 6); }
        let off = if expected.0 == NO_TIME { 1000 } else { (run - expected.0).clamp(-600, 600) };
        let (size, size_before) = (known.size[to as usize], known.size[from as usize]);
        let hints = Hints {
            place: next as i32, state: context!(run, w.before.1) as i32, trust: context!(off, votes & 7) as i32,
            a: 0, b: context!(self.feed, size, size_before, w.before.1) as i32, c: context!(to) as i32,
            likely: 0, before: (run, w.before.1),
        };
        (run, self.time(m, DWELL, truth.1, &asks, same_run, &hints))
    }

    #[allow(clippy::too_many_arguments)]
    pub(super) fn run<B: Bits>(&self, m: &mut Model<B>, truth: i32, w: &Walk, guess: &Guess, failed: bool,
                    known: &Known, least: i32) -> i32 {
        let leg = self.legs[w.stop];
        let (from, to) = known.net.ends[leg as usize];
        let ends = w.stop + 1 == self.legs.len();
        let Guess { pairs, expected, votes, .. } = guess;
        let mut asks = Asks::from(least);
        asks.add(expected.0, 0);
        for (i, pair) in pairs.iter().enumerate() { asks.add(pair.0, 1 + i); }
        let short = unpacked(known.of_leg[leg as usize]).0;
        let back = known.net.back[leg as usize];
        let back = if back == NONE { NO_TIME } else { unpacked(known.of_leg[back as usize]).0 };
        asks.add(short, 9);
        let typical = known.typical(self.feed, known.length((from, to)));
        let likely = (typical * w.pace).max(60.0);
        let about = if likely < 600.0 { (likely / 20.0) as u32 } else { 30 + (likely / 60.0) as u32 };
        let near = |time: i32| if time == NO_TIME { -1 } else { time / 60 };
        let hints = Hints {
            place: self.places[w.stop] as i32, state: context!(w.before.0, w.before.1) as i32,
            trust: context!(votes & 7, w.history & 3, failed) as i32,
            a: context!(about, near(expected.0), near(back)) as i32,
            b: context!(near(short), near(back)) as i32, c: 0,
            likely: likely as i32, before: w.before,
        };
        self.time(m, RUN, truth, &asks, ends && expected.0 != NO_TIME, &hints)
    }

    /// A time: one of those to ask for, or another. not_first: whether the first one is known to be wrong.
    #[allow(clippy::too_many_arguments)]
    pub(super) fn time<B: Bits>(&self, m: &mut Model<B>, kind: usize, value: i32, asks: &Asks, not_first: bool,
                     hints: &Hints) -> i32 {
        let &Hints { place, state, trust, a, .. } = hints;
        let skipped = usize::from(not_first);
        let [first, second, third] = [asks.times[0], asks.times[1], asks.times[2]];
        for i in skipped..asks.count.min(MOST_ASKED + skipped) {
            let (guess, votes, asked) = (asks.times[i], asks.votes[i] as i32, i as i32);
            let (rest, minutes) = (guess.rem_euclid(60), guess.div_euclid(60) + 15);
            let from_first = guess - first;
            let rows = [
                [from_first, second - first, third - first, asked],
                [votes, trust, (asks.least >= 0).into(), asked],
                [a, 0, rest, minutes],
                [place, state, rest, minutes],
            ];
            let choice = votes as u32 & 0x7f | u32::from(not_first) << 7;
            if ask(m, kind, 1 + asked as u32, guess == value, &rows, choice) { return guess; }
        }
        self.new_time(m, kind + RUN_NEW - RUN, value, asks, hints)
    }

    /// A time that no guess gave: in whole minutes from what is likely, or in the feed's smaller unit.
    #[inline(never)]
    pub(super) fn new_time<B: Bits>(
        &self, m: &mut Model<B>, kind: usize, value: i32, asks: &Asks, hints: &Hints,
    ) -> i32 {
        let &Hints { place, b, c, likely, before, .. } = hints;
        let feed = self.feed as i32;
        let asked = asks.count.min(5) as i32;
        let guess = if asks.count > 0 { asks.times[0] } else { NO_TIME };
        let guess2 = if asks.count > 1 { asks.times[1] } else { NO_TIME };
        let is_dwell = kind == DWELL_NEW;
        let whole = self.unit == 60 || ask(m, kind, 60, value % 60 == 0, &[[feed, 0, 0, 0],
            [feed, before.0 % 60, before.1 % 60, 0], [guess % 60, feed, 0, 0],
            [self.stops[0] as i32, self.stops.len() as i32, 0, 0]], 1);
        let from = if is_dwell { 0 } else if guess == NO_TIME { likely } else { guess };
        let step = if whole { 60 } else { 1 };
        let from = (from + step / 2).div_euclid(step) * step;
        let rows = &[
            [b, from, 0, 0],
            [from, whole.into(), asks.least.saturating_sub(from).max(-600), 0],
            if is_dwell { [c, from, 0, 0] } else { [feed, guess2.wrapping_sub(guess), 0, 0] },
            if is_dwell { [guess, guess2, 0, 0] } else { [place, from, 0, 0] },
        ];
        if whole { return from + 60 * number(m, kind, value.wrapping_sub(from) / 60, rows, asked as u32); }
        let fits = self.unit == 1
            || ask(m, kind, 61, value % self.unit == 0, &[[feed, 0, 0, 0], [feed, before.0 % self.unit, 0, 0]], 2);
        let unit = if fits { self.unit } else { 1 };
        let from = from.div_euclid(unit) * unit;
        from + unit * number(m, kind, value.wrapping_sub(from) / unit, rows, 10 + asked as u32)
    }
}
