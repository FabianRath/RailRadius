//! Running days as bits, and how a pattern not met before is told: week by week, each mostly like the week before.
use super::DAY_KINDS;
use super::choice::{Choice, HASHED};
use super::coder::{Bits, Model};

/// A bit per day from some Monday on.
pub type Set = Vec<u64>;

/// Many sets one after the other, and of each what is asked most.
#[derive(Default)]
pub struct Patterns {
    words: Vec<u64>,
    about: Vec<About>,
}

#[derive(Clone, Copy)]
pub struct About {
    at: u32,
    words: u16,
    pub days: u16, // how many it has
    pub first: u16, // and the first and the last one
    pub last: u16,
    pub uses: u32, // how many trips have it so far
}

impl Patterns {
    pub fn push(&mut self, set: &[u64]) {
        let first = set.iter().position(|&word| word != 0).map_or(0, |at| 64 * at as u32 + set[at].trailing_zeros());
        let last = 64 * set.len() as u32 - set.last().map_or(0, |word| 1 + word.leading_zeros());
        self.about.push(
            About {
                at: self.words.len() as u32,
                words: set.len() as u16,
                days: count(set) as u16,
                first: first as u16,
                last: last as u16,
                uses: 0
            }
        );
        self.words.extend(set);
    }

    pub fn len(&self) -> usize {
        self.about.len()
    }

    #[inline(always)]
    pub fn about(&self, pattern: usize) -> About {
        self.about[pattern]
    }

    pub fn use_once(&mut self, pattern: usize) -> u32 {
        self.about[pattern].uses += 1;
        self.about[pattern].uses
    }

    #[inline(always)]
    pub fn get(&self, pattern: usize) -> &[u64] {
        let about = self.about[pattern];
        &self.words[about.at as usize..][..usize::from(about.words)]
    }
}

pub const WEEK: usize = 7;
// The kinds of numbers a new pattern takes: its first week, the days of its first week and of the later ones
const FIRST_WEEK: usize = DAY_KINDS + 4;
const DAY: usize = DAY_KINDS + 6;
const FIRST_WEEK_DAY: usize = DAY_KINDS + 16;
// What a week may be besides its days: another one, or that no more come
const NO_WEEK: u32 = 200;
const OVER: u32 = 201;
const LIKE_PATTERNS: usize = 12;
const WHOLE_WEEK: u32 = (1 << WEEK) - 1;

#[inline(always)]
pub fn has(set: &[u64], day: usize) -> bool {
    set.get(day / 64).is_some_and(|word| word >> (day % 64) & 1 == 1)
}

#[inline(always)]
pub fn meets(a: &[u64], b: &[u64]) -> bool {
    a.iter().zip(b).fold(0, |all, (a, b)| all | a & b) != 0
}

pub fn add(to: &mut Set, days: &[u64]) {
    if to.len() < days.len() { to.resize(days.len(), 0); }
    for (to, days) in to.iter_mut().zip(days) { *to |= days; }
}

pub fn count(set: &[u64]) -> u32 {
    set.iter().map(|word| word.count_ones()).sum()
}

/// The seven days from the day on, the first one lowest.
#[inline(always)]
fn week_from(set: &[u64], day: usize) -> u32 {
    let word = |at: usize| set.get(at).copied().unwrap_or(0);
    let (at, shift) = (day / 64, day % 64);
    let low = word(at) >> shift;
    let high = if shift > 64 - WEEK { word(at + 1) << (64 - shift) } else { 0 };
    (low | high) as u32 & WHOLE_WEEK
}

/// The 64 days from the day on.
fn word_from(set: &[u64], day: usize) -> u64 {
    let word = |at: usize| set.get(at).copied().unwrap_or(0);
    let (at, shift) = (day / 64, day % 64);
    word(at) >> shift | if shift > 0 { word(at + 1) << (64 - shift) } else { 0 }
}

/// The day's bit of 7, 14, 21 and 28 days before, the last week's highest.
pub fn weeks_before(set: &[u64], day: usize) -> u32 {
    (1..=4).fold(0, |all, week| all << 1 | u32::from(day >= WEEK * week && has(set, day - WEEK * week)))
}

const FOLLOWED: usize = 3;
const FOLLOWED_BITS: u32 = 17;

/// The weeks that came last after something, and how often each.
#[derive(Clone, Copy, Default)]
struct Followed {
    check: u16,
    weeks: [(u8, u8); FOLLOWED],
}

impl Followed {
    fn of(self, key: u32) -> [(u32, u32); FOLLOWED] {
        if self.check != key as u16 {
            [(0, 0); FOLLOWED]
        } else { self.weeks.map(|(week, times)| (week.into(), times.into())) }
    }

    fn add(&mut self, key: u32, week: u32) {
        if self.check != key as u16 { *self = Followed { check: key as u16, ..Default::default() }; }
        let place = self.weeks.iter().position(|&(other, times)| times > 0 && u32::from(other) == week);
        let times = place.map_or(0, |place| self.weeks[place].1);
        self.weeks.copy_within(..place.unwrap_or(FOLLOWED - 1), 1);
        self.weeks[0] = (week as u8, times.saturating_add(1));
    }
}

/// What is known about a trip before its days are told.
#[derive(Default)]
pub struct Around {
    pub feed: usize,
    pub first: u32, // stations
    pub middle: u32,
    pub last: u32,
    pub sequence: u32,
    pub same: Set, // the days other trips of the same time run
    pub near: Set, // those of nearly the same time
    pub rest: Set, // the days the trips of the time before ran, without those of this time
    pub left: u32, // how many other trips of this time and of nearly this time are not told yet
}

/// What earlier patterns of each feed did on each day.
pub struct Teller {
    pub weeks: usize,
    pub first_day: usize,
    habits: Vec<[i8; 2]>, // by feed and day: whether those that ran a week before run, and those that did not
    before: Vec<Set>, // each feed's pattern told last
    followed: Vec<Followed>, // by the hash of what was before
    learn_from: [u32; 4],
    choice: Choice<13>,
    weeks_known: Vec<u32>,
    traits: Vec<u16>,
}

impl Teller {
    pub fn new(feeds: usize, weeks: usize, first_day: usize) -> Self {
        Teller {
            weeks,
            first_day,
            habits: vec![[0; 2]; feeds * weeks * WEEK],
            before: vec![Set::new(); feeds],
            followed: vec![Followed::default(); 1 << FOLLOWED_BITS],
            learn_from: [0; 4],
            choice: Choice::new(),
            weeks_known: Vec::new(),
            traits: Vec::new(),
        }
    }

    /// A pattern not met before; truth is its days when writing. `older` is, in an update, the days the trip had
    /// before, and the day after the last one of its feed then.
    pub fn tell<B: Bits>(
        &mut self, m: &mut Model<B>, around: &Around, patterns: &Patterns, lists: [&[u16]; 3], older: Option<(
            &[u64],
            usize,
        )>, truth: &[u64],
    ) -> Set {
        let feed = around.feed;
        let start = self.first_day / WEEK;
        let truth_start = (start..self.weeks).find(|&week| week_from(truth, week * WEEK) != 0).unwrap_or(start);
        let rest_start = (start..start + 40).find(
            |&week| week_from(&around.rest, week * WEEK) & !week_from(&around.same, week * WEEK) != 0
        ).unwrap_or(99);
        let before_start =
            (start..start + 40).find(|&week| week_from(&self.before[feed], week * WEEK) != 0).unwrap_or(99);
        let older_start = older.map_or(98, |(days, _)| {
            (start..start + 40).find(|&week| week_from(days, week * WEEK) != 0).unwrap_or(99)
        });
        let line = context!(around.first.min(around.last), around.first.max(around.last));
        let state = u32::from(around.same.is_empty()) | u32::from(around.near.is_empty()) << 1 | around.left << 2;
        let contexts = [
            context!(feed),
            context!(feed, state),
            context!(rest_start),
            context!(feed, rest_start, before_start),
            context!(feed, before_start),
            context!(around.first),
            context!(around.last),
            context!(around.sequence), context!(older_start), context!(feed, older_start),
        ];
        let start = start + m.number(FIRST_WEEK, (truth_start - start) as u32, &contexts, state & 3) as usize;
        let mut set = vec![0u64; (self.weeks * WEEK).div_ceil(64)];
        // How many weeks were not as before
        let mut strays = 0u32;
        let mut history = 0u32; // whether the last weeks were as expected
        for week in start..self.weeks {
            let monday = week * WEEK;
            let last = if monday >= WEEK { week_from(&set, monday - WEEK) } else { 0 };
            let second = if monday >= 2 * WEEK { week_from(&set, monday - 2 * WEEK) } else { 0 };
            let third = if monday >= 3 * WEEK { week_from(&set, monday - 3 * WEEK) } else { 0 };
            let (same, near, rest) =
                (week_from(&around.same, monday), week_from(&around.near, monday), week_from(&around.rest, monday));
            let above = week_from(&self.before[feed], monday);
            // What the days are if nothing changes, but for what the feed's other trains did on them
            let mut guess = 0u32;
            for i in 0..WEEK {
                let ran = last >> i & 1;
                let habit = self.habits[feed * self.weeks * WEEK + monday + i][ran as usize];
                let runs = if habit > 2 { 1 } else if habit < -2 { 0 } else { ran };
                guess |= runs << i;
            }
            guess &= !same;
            if monday < self.first_day { guess = guess >> (self.first_day - monday) << (self.first_day - monday); }
            // In an update the days it had before, and after their end as expected
            let as_before = older.map(|(days, end)| {
                let inside = WHOLE_WEEK & !(WHOLE_WEEK << end.saturating_sub(monday).min(WEEK));
                let kind = if inside == WHOLE_WEEK { 1 } else if inside == 0 { 2 } else { 3 };
                (week_from(days, monday) & inside | guess & !inside, kind)
            });
            let over = truth.len() <= monday / 64 || word_from(truth, monday) == 0
                && truth.iter().skip(monday / 64 + 1).all(|&word| word == 0);
            let truth = week_from(truth, monday);
            let mut told = 0;
            let mut known = None;
            let mut tried = [false; 128];
            if week > start {
                // What the patterns used last did that ran on the same days of the last weeks
                let mut like = [NO_WEEK; 3];
                let from = monday.saturating_sub(3 * WEEK);
                let mask = (1u64 << (monday - from)) - 1;
                let past = word_from(&set, from) & mask;
                for (like, list) in like.iter_mut().zip(lists) {
                    for &pattern in list.iter().take(LIKE_PATTERNS) {
                        let other = patterns.get(usize::from(pattern));
                        if word_from(other, from) & mask == past { *like = week_from(other, monday); break; }
                    }
                }
                let keys = [
                    context!(feed, week, last), context!(line, week, last), context!(feed, week, last, second),
                    context!(around.sequence, week),
                ];
                let seen = keys.map(|key| self.followed[key as usize >> (32 - FOLLOWED_BITS)].of(key));
                self.weeks_known.clear();
                let first_seen = seen.iter().flatten().filter(|&&(_, times)| times > 0).map(|&(week, _)| week);
                for other in as_before.map(|(week, _)| week).into_iter().chain([guess, last]).chain(like)
                    .chain(first_seen).chain([0, second, above & !same]) {
                    if other < 128 && !tried[other as usize] {
                        tried[other as usize] = true;
                        self.weeks_known.push(other);
                    }
                }
                if last == 0 { self.weeks_known.push(OVER); }
                self.weeks_known.push(NO_WEEK);
                self.traits.clear();
                let calm = u32::from(last == second) | u32::from(second == third) << 1;
                let changed = u32::from(guess != last);
                let pause = u32::from(second != 0) + 2 * u32::from(third != 0);
                let log = |number: u32| u32::BITS - number.leading_zeros();
                let totals = seen.map(|seen| log(seen.iter().map(|&(_, times)| times).sum()).min(7));
                for &other in &self.weeks_known {
                    let kind = match other { NO_WEEK => 3, OVER => 2, 0 => 1, _ => 0 };
                    let times = [0, 1, 2, 3].map(
                        |i| log(seen[i].iter().find(|&&(week, _)| week == other).map_or(0, |&(_, times)| times)).min(7)
                    );
                    let place = |i: usize| seen[i].iter().position(
                        |&(week, times)| week == other && times > 0
                    ).unwrap_or(3) as u32;
                    let is = |one: u32| u32::from(one == other);
                    let real = other < 128;
                    let clash = if real {
                        (other & same).count_ones().min(2) | u32::from(other & near != 0) << 2 | u32::from(
                            rest & !same & !other != 0
                        ) << 3
                    } else { 16 | u32::from(rest & !same != 0) };
                    let equal = is(guess) | is(last) << 1 | is(second) << 2 | is(above) << 3;
                    let likes = is(like[0]) | is(like[1]) << 1 | is(like[2]) << 2 | u32::from(
                        like[0] == NO_WEEK
                    ) << 3 | u32::from(like[1] == NO_WEEK) << 4 | u32::from(like[2] == NO_WEEK) << 5;
                    self.traits.extend([
                        times[0] | totals[0] << 3 | place(0) << 6 | kind << 9 | is(guess) << 11,
                        times[1] | totals[1] << 3 | place(1) << 6 | kind << 9 | is(guess) << 11,
                        times[2] | totals[2] << 3 | place(2) << 6 | kind << 9,
                        times[3] | totals[3] << 3 | place(3) << 6 | kind << 9,
                        equal | calm << 4 | changed << 6 | kind << 7,
                        likes | is(guess) << 6 | kind << 7,
                        clash | is(guess) << 5 | is(last) << 6 | kind << 7,
                        (history & 63) | is(guess) << 6 | kind << 7 | changed << 9,
                        context!(last, other) >> HASHED,
                        context!(feed, week, other) >> HASHED,
                        kind | pause << 2 | around.left << 4 | is(guess) << 8,
                        context!(feed, pause, kind, is(guess), is(last)) >> HASHED,
                        as_before.map_or(0, |(week, inside)| {
                            is(week) | inside << 1 | strays.min(3) << 3 | kind << 5 | is(guess) << 7 | is(like[2]) << 8
                        }),
                    ].map(|number| number as u16));
                }
                let answer = if last == 0 && over { OVER } else if tried[truth as usize] { truth } else { NO_WEEK };
                let place = self.weeks_known.iter().position(|&other| other == answer).unwrap_or(0);
                let answer = self.weeks_known[self.choice.choose(m, &self.traits, place)];
                if answer == OVER { break; }
                history = history << 1 | u32::from(answer == guess);
                if answer != NO_WEEK { known = Some(answer); }
                self.learn_from = keys;
            }
            if let Some(week) = known { told = week; } else {
                for i in 0..WEEK {
                    let at = monday + i;
                    if at < self.first_day { continue; }
                    if i == WEEK - 1 {
                        // The last day where the one or the other makes a week that it is not
                        if tried[told as usize] { told |= 1 << i; break; }
                        if tried[told as usize | 1 << i] { break; }
                        if week == start && told == 0 { told = 1 << i; break; }
                    }
                    let ran = weeks_before(&set, at);
                    let bit = |week: u32| week >> i & 1;
                    let yesterday = if i > 0 { told >> (i - 1) & 1 } else { last >> (WEEK - 1) };
                    let covered = bit(same) | bit(near) << 1 | bit(rest) << 2 | u32::from(
                        at >= WEEK && has(&around.same, at - WEEK)
                    ) << 3;
                    let so_far = told | 1 << i;
                    let differs = u32::from(told != guess & ((1 << i) - 1)) | u32::from(week == start) << 1;
                    let contexts = [
                        context!(so_far, bit(guess), week == start),
                        context!(i, ran, yesterday, bit(guess), differs),
                        context!(feed, at, ran >> 3, differs),
                        context!(feed, at, so_far),
                        context!(covered, ran >> 2, yesterday, differs),
                        context!(covered, around.left, bit(guess), i),
                        if week == start { context!(around.sequence, so_far) } else { 0 },
                        if week == start { context!(around.first, so_far) } else { 0 },
                        if week == start { context!(week_from(&self.before[feed], monday + WEEK), so_far) } else { 0 },
                        context!(bit(above), bit(guess), yesterday, i > 0 && bit(above << 1) == yesterday, differs),
                        if week == start { context!(rest & !same, so_far) } else { context!(last, so_far) },
                        context!(line, at, ran >> 3),
                        context!(
                            as_before.map_or(9, |(week, _)| bit(week)),
                            strays.min(2),
                            bit(guess),
                            so_far == 1 << i,
                        ),
                    ];
                    let day = if week == start { FIRST_WEEK_DAY } else { DAY };
                    told |= m.decide(day, 1, bit(truth), &contexts, bit(guess) | differs << 1 | covered << 3) << i;
                }
            }
            strays += u32::from(as_before.is_some_and(|(week, _)| week != told));
            if week > start {
                for key in self.learn_from { self.followed[key as usize >> (32 - FOLLOWED_BITS)].add(key, told); }
            }
            for i in 0..WEEK {
                let habit = &mut self.habits[feed * self.weeks * WEEK + monday + i][(last >> i & 1) as usize];
                *habit = (*habit + if told >> i & 1 == 1 { 1 } else { -1 }).clamp(-20, 20);
                if told >> i & 1 == 1 { set[(monday + i) / 64] |= 1 << ((monday + i) % 64); }
            }
        }
        while set.last() == Some(&0) { set.pop(); }
        self.before[feed].clone_from(&set);
        set
    }
}
