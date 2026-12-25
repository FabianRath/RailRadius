//! Running days: a service's exact days ([`ServiceDays`]), each distinct set once ([`DayPatterns`]), and the masks a
//! search compares them as, per horizon (#274). Their Java counterparts: `ServiceDays`, `DayPatterns`, `SearchHorizon`,
//! `NetworkMode`.

use std::collections::HashMap;

const DAYS_PER_WORD: i32 = 64;

/// The days a GTFS service runs, as a bitset over epoch days: bit j of `words[i]` is epoch day
/// `(first_word + i) * 64 + j`. `every_day` marks a trip whose feed has no calendar: it runs on every day, has no
/// words, and keeps that meaning through every operation (Java's `EVERY_DAY`, compared by identity there).
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct ServiceDays {
    every_day: bool,
    first_word: i32,
    words: Vec<u64>,
}

impl ServiceDays {
    pub const fn every_day() -> Self {
        ServiceDays { every_day: true, first_word: 0, words: Vec::new() }
    }

    pub fn new(first_word: i32, words: Vec<u64>) -> Self {
        ServiceDays { every_day: false, first_word, words }
    }

    pub fn is_every_day(&self) -> bool {
        self.every_day
    }

    /// The days of this service on which `later` runs `day_shift` days (0 to 63) later.
    pub fn intersect(&self, later: &ServiceDays, day_shift: i32) -> ServiceDays {
        if later.every_day {
            return self.clone();
        }
        if self.every_day {
            return later.moved_back(day_shift);
        }
        let result = (0..self.words.len())
            .map(|i| self.words[i] & later.word_moved_back(self.first_word + i as i32, day_shift))
            .collect();
        trimmed(self.first_word, result)
    }

    /// The days on which this service or `other` runs.
    pub fn union(&self, other: &ServiceDays) -> ServiceDays {
        if self.every_day || other.every_day {
            return ServiceDays::every_day();
        }
        if other.words.is_empty() {
            return self.clone();
        }
        if self.words.is_empty() {
            return other.clone();
        }
        let first = self.first_word.min(other.first_word);
        let last = (self.first_word + self.words.len() as i32).max(other.first_word + other.words.len() as i32);
        let words = (first..last).map(|word| self.word_at(word) | other.word_at(word)).collect();
        ServiceDays::new(first, words)
    }

    /// The days from `epoch_day` on.
    pub fn from(&self, epoch_day: i32) -> ServiceDays {
        if self.every_day {
            return self.clone();
        }
        let first_kept = epoch_day.div_euclid(DAYS_PER_WORD) - self.first_word;
        if first_kept < 0 {
            return self.clone();
        }
        let mut result = self.words.clone();
        let cleared = (first_kept as usize).min(result.len());
        result[..cleared].fill(0);
        if (first_kept as usize) < result.len() {
            result[first_kept as usize] &= u64::MAX << epoch_day.rem_euclid(DAYS_PER_WORD);
        }
        trimmed(self.first_word, result)
    }

    /// The days before `epoch_day`.
    pub fn before(&self, epoch_day: i32) -> ServiceDays {
        if self.every_day {
            return self.clone();
        }
        let cut = epoch_day.div_euclid(DAYS_PER_WORD) - self.first_word;
        if cut >= self.words.len() as i32 {
            return self.clone();
        }
        let mut result = self.words.clone();
        let from = (cut + 1).max(0) as usize;
        if from < result.len() {
            result[from..].fill(0);
        }
        if cut >= 0 {
            result[cut as usize] &= (1u64 << epoch_day.rem_euclid(DAYS_PER_WORD)) - 1;
        }
        trimmed(self.first_word, result)
    }

    /// True if it never runs; an every-day service runs on every day.
    pub fn is_empty(&self) -> bool {
        !self.every_day && self.words.is_empty()
    }

    /// How many days it runs; 0 for an every-day service.
    pub fn day_count(&self) -> u32 {
        self.words.iter().map(|word| word.count_ones()).sum()
    }

    /// The epoch days, ascending; none for an every-day service.
    pub fn epoch_days(&self) -> impl Iterator<Item = i32> + '_ {
        self.words.iter().enumerate().flat_map(move |(i, &word)| {
            let base = (self.first_word + i as i32) * DAYS_PER_WORD;
            BitIter(word).map(move |bit| base + bit as i32)
        })
    }

    /// Every day `day_shift` (0 to 63) days earlier.
    fn moved_back(&self, day_shift: i32) -> ServiceDays {
        if day_shift == 0 || self.every_day {
            return self.clone();
        }
        // Moving back can reach into the word before the first one
        let result = (0..=self.words.len() as i32)
            .map(|i| self.word_moved_back(self.first_word - 1 + i, day_shift))
            .collect();
        trimmed(self.first_word - 1, result)
    }

    /// The 64 days from the epoch day on, a bit per day.
    pub fn dates_from(&self, epoch_day: i32) -> u64 {
        if self.every_day {
            return u64::MAX;
        }
        self.word_moved_back(epoch_day.div_euclid(DAYS_PER_WORD), epoch_day.rem_euclid(DAYS_PER_WORD))
    }

    /// Word `word` as if every day ran `day_shift` days earlier.
    fn word_moved_back(&self, word: i32, day_shift: i32) -> u64 {
        let low = self.word_at(word) >> day_shift;
        if day_shift == 0 { low } else { low | self.word_at(word + 1) << (DAYS_PER_WORD - day_shift) }
    }

    fn word_at(&self, word: i32) -> u64 {
        let i = word - self.first_word;
        if i >= 0 && (i as usize) < self.words.len() { self.words[i as usize] } else { 0 }
    }
}

fn trimmed(first_word: i32, words: Vec<u64>) -> ServiceDays {
    let start = words.iter().position(|&word| word != 0).unwrap_or(words.len());
    let end = words.iter().rposition(|&word| word != 0).map_or(start, |last| last + 1);
    ServiceDays::new(first_word + start as i32, words[start..end].to_vec())
}

/// The set bits of a word, lowest first.
struct BitIter(u64);

impl Iterator for BitIter {
    type Item = u32;

    fn next(&mut self) -> Option<u32> {
        if self.0 == 0 {
            return None;
        }
        let bit = self.0.trailing_zeros();
        self.0 &= self.0 - 1;
        Some(bit)
    }
}

/// How far ahead a search looks for the days its trains run (#274).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Horizon {
    FourWeeks,
    WholeTimetable,
}

/// How many days from today on the default horizon tells apart, one bit per date.
pub const HORIZON_DAYS: i32 = 28;
pub const HORIZON_ALL: u64 = (1 << HORIZON_DAYS) - 1;
const DAYS_PER_WEEK: i32 = 7;
const WEEKS_PER_PERIOD: i32 = 6;
const PERIODS: i32 = 9;
const DAYS_PER_PERIOD: i32 = DAYS_PER_WEEK * WEEKS_PER_PERIOD;
const PERIOD_HORIZON_DAYS: i32 = PERIODS * DAYS_PER_PERIOD;
// 1970-01-01, epoch day 0, was a Thursday
const EPOCH_WEEKDAY: i32 = 3;
const SUNDAY: i32 = 6;
const PERIOD_ALL: u64 = (1 << (PERIODS * DAYS_PER_WEEK)) - 1;
const SUNDAYS: u64 = {
    let mut mask = 0;
    let mut period = 0;
    while period < PERIODS {
        mask |= 1 << (period * DAYS_PER_WEEK + SUNDAY);
        period += 1;
    }
    mask
};

impl Horizon {
    /// The horizon a request names as `4w` or `all`; four weeks when it names none.
    pub fn parse(name: &str) -> Result<Horizon, String> {
        match name {
            "4w" => Ok(Horizon::FourWeeks),
            "all" => Ok(Horizon::WholeTimetable),
            _ => Err("The horizon must be 4w or all".to_string()),
        }
    }

    /// The search's day mask of the service's days as of today: a bit per date of the 4 weeks, or per weekday of
    /// each 6-week period of the whole timetable.
    pub fn mask(self, days: &ServiceDays, today: i32) -> u64 {
        match self {
            Horizon::FourWeeks => {
                if days.every_day {
                    return HORIZON_ALL;
                }
                days.epoch_days()
                    .filter(|&day| day >= today && day < today + HORIZON_DAYS)
                    .fold(0, |mask, day| mask | 1 << (day - today))
            }
            Horizon::WholeTimetable => {
                if days.every_day {
                    return PERIOD_ALL;
                }
                let periods_start = today - weekday(today);
                days.epoch_days()
                    .filter(|&day| day >= today && day < periods_start + PERIOD_HORIZON_DAYS)
                    .fold(0, |mask, day| {
                        let offset = day - periods_start;
                        mask | 1 << (offset / DAYS_PER_PERIOD * DAYS_PER_WEEK + offset % DAYS_PER_WEEK)
                    })
            }
        }
    }

    /// The mask as if every day ran `day_shift` (0 or 1) days later: a wait past midnight.
    pub fn moved_forward(self, mask: u64, day_shift: u32) -> u64 {
        match self {
            Horizon::FourWeeks => (mask << day_shift) & HORIZON_ALL,
            Horizon::WholeTimetable => {
                if day_shift == 0 {
                    return mask;
                }
                // A Sunday becomes the Monday of its own period and of the next one
                let sundays = mask & SUNDAYS;
                ((mask & !SUNDAYS) << 1) | (sundays >> SUNDAY) | ((sundays << 1) & PERIOD_ALL)
            }
        }
    }

    /// The days from today on that the horizon holds: those the search compares, and the journey shows.
    pub fn upcoming(self, days: &ServiceDays, today: i32) -> ServiceDays {
        let from_today = days.from(today);
        match self {
            Horizon::FourWeeks => from_today.before(today + HORIZON_DAYS),
            Horizon::WholeTimetable => from_today,
        }
    }
}

/// Monday 0 to Sunday 6.
pub fn weekday(epoch_day: i32) -> i32 {
    (epoch_day + EPOCH_WEEKDAY).rem_euclid(DAYS_PER_WEEK)
}

/// Which trips a search rides (#280): live only current sources, theoretical also expired feeds' trips on their
/// rolling calendar. The network reach (#281) is searched on the server only.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Mode {
    Live,
    Theoretical,
    Network,
}

const THEORETICAL_BIT: u8 = 0b100;
const TIER_BITS: u8 = 0b11;
const EXACT_TIER: u8 = 0;

impl Mode {
    pub fn parse(name: &str) -> Result<Mode, String> {
        match name {
            "live" => Ok(Mode::Live),
            "theoretical" => Ok(Mode::Theoretical),
            "network" => Ok(Mode::Network),
            _ => Err("The mode must be live, theoretical or network".to_string()),
        }
    }

    /// Whether a search in this mode rides the trip with this quality byte.
    pub fn rides(self, quality_bits: u8) -> bool {
        self != Mode::Live || !is_theoretical(quality_bits)
    }
}

/// Whether a trip's quality byte marks it as only the theoretical mode's.
pub fn is_theoretical(quality_bits: u8) -> bool {
    quality_bits & THEORETICAL_BIT != 0
}

/// Whether a trip's days are estimated: not an exact feed's, or a theoretical trip's made-up calendar (#259, #280).
pub fn is_estimated(quality_bits: u8) -> bool {
    quality_bits & TIER_BITS != EXACT_TIER || is_theoretical(quality_bits)
}

/// The distinct running days of the trips, each once; a trip refers to its pattern by index.
pub struct DayPatterns {
    patterns: Vec<ServiceDays>,
}

impl DayPatterns {
    pub fn new(patterns: Vec<ServiceDays>) -> Self {
        DayPatterns { patterns }
    }

    /// Each pattern's first word, its words as CSR (`word_start` has one more entry than there are patterns), and
    /// the patterns that are every day: as Java's `DayPatterns.writeTo` lays them out.
    pub fn from_columns(first_words: &[i32], word_start: &[i32], words: &[u64], every_day_patterns: &[i32]) -> Self {
        let mut patterns: Vec<ServiceDays> = (0..first_words.len())
            .map(|pattern| {
                let range = word_start[pattern] as usize..word_start[pattern + 1] as usize;
                ServiceDays::new(first_words[pattern], words[range].to_vec())
            })
            .collect();
        for &pattern in every_day_patterns {
            patterns[pattern as usize] = ServiceDays::every_day();
        }
        DayPatterns::new(patterns)
    }

    pub fn days(&self, pattern: usize) -> &ServiceDays {
        &self.patterns[pattern]
    }

    /// The patterns' [`ServiceDays::dates_from`] the epoch day, by pattern index.
    pub fn dates_from(&self, epoch_day: i32) -> Vec<u64> {
        self.patterns.iter().map(|days| days.dates_from(epoch_day)).collect()
    }

    /// The patterns' masks of the horizon as of the epoch day, by pattern index.
    pub fn horizon_masks(&self, horizon: Horizon, today: i32) -> Vec<u64> {
        self.patterns.iter().map(|days| horizon.mask(days, today)).collect()
    }
}

/// Hands out one index per distinct days, as Java's `DayPatterns.Builder`.
#[derive(Default)]
pub struct DaysInterner {
    index_by_days: HashMap<ServiceDays, usize>,
    days: Vec<ServiceDays>,
}

impl DaysInterner {
    pub fn intern(&mut self, days: ServiceDays) -> usize {
        if let Some(&index) = self.index_by_days.get(&days) {
            return index;
        }
        self.days.push(days.clone());
        self.index_by_days.insert(days, self.days.len() - 1);
        self.days.len() - 1
    }

    pub fn days(&self, index: usize) -> &ServiceDays {
        &self.days[index]
    }

    /// The distinct days, by index.
    pub fn into_days(self) -> Vec<ServiceDays> {
        self.days
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn days_of(epoch_days: &[i32]) -> ServiceDays {
        epoch_days.iter().fold(ServiceDays::new(0, Vec::new()), |all, &day| {
            all.union(&ServiceDays::new(day.div_euclid(64), vec![1 << day.rem_euclid(64)]))
        })
    }

    #[test]
    fn intersect_counts_the_later_service_a_day_back() {
        let first = days_of(&[100, 101, 102]);
        let later = days_of(&[102, 103]);
        assert_eq!(first.intersect(&later, 1).epoch_days().collect::<Vec<_>>(), vec![101, 102]);
    }

    #[test]
    fn every_day_keeps_the_other_sides_days() {
        let some = days_of(&[200, 270]);
        assert_eq!(ServiceDays::every_day().intersect(&some, 0), some);
        assert!(some.union(&ServiceDays::every_day()).is_every_day());
    }

    #[test]
    fn from_and_before_cut_at_the_day() {
        let days = days_of(&[63, 64, 65, 130]);
        assert_eq!(days.from(64).epoch_days().collect::<Vec<_>>(), vec![64, 65, 130]);
        assert_eq!(days.before(65).epoch_days().collect::<Vec<_>>(), vec![63, 64]);
    }

    #[test]
    fn dates_from_a_day_reach_into_the_next_word() {
        let days = days_of(&[99, 100, 127, 128, 163, 164]);
        assert_eq!(days.dates_from(100), 1 | 1 << 27 | 1 << 28 | 1 << 63);
        assert_eq!(days.dates_from(64), 1 << 35 | 1 << 36 | 1 << 63);
    }

    #[test]
    fn four_weeks_mask_has_a_bit_per_date_from_today() {
        let days = days_of(&[999, 1000, 1027, 1028]);
        assert_eq!(Horizon::FourWeeks.mask(&days, 1000), 1 | 1 << 27);
        assert_eq!(Horizon::FourWeeks.moved_forward(1 << 27 | 1, 1), 2);
    }

    #[test]
    fn whole_timetable_sunday_moves_to_both_mondays() {
        let sunday = 1 << SUNDAY;
        assert_eq!(Horizon::WholeTimetable.moved_forward(sunday, 1), 1 | 1 << DAYS_PER_WEEK);
    }

    // 2026-01-01, a Thursday: the periods start on Monday 2025-12-29
    const THURSDAY: i32 = 20_454;

    #[test]
    fn whole_timetable_mask_has_a_bit_per_weekday_of_each_period_from_today() {
        // Thursday and Monday of period 0, Monday of period 1
        let days = days_of(&[THURSDAY, THURSDAY + 4, THURSDAY + 39]);
        assert_eq!(Horizon::WholeTimetable.mask(&days, THURSDAY), 1 << 3 | 1 | 1 << DAYS_PER_WEEK);
        // The day before today, and the Monday after the last period
        let outside = days_of(&[THURSDAY - 1, THURSDAY - 3 + PERIOD_HORIZON_DAYS]);
        assert_eq!(Horizon::WholeTimetable.mask(&outside, THURSDAY), 0);
    }

    #[test]
    fn a_service_without_calendar_runs_on_every_day_of_the_horizon() {
        assert_eq!(Horizon::FourWeeks.mask(&ServiceDays::every_day(), THURSDAY), HORIZON_ALL);
        assert_eq!(HORIZON_ALL.count_ones(), HORIZON_DAYS as u32);
        assert_eq!(Horizon::WholeTimetable.mask(&ServiceDays::every_day(), THURSDAY), PERIOD_ALL);
    }

    #[test]
    fn the_last_periods_sunday_moves_only_to_its_own_monday_and_no_shift_keeps_the_mask() {
        let last_sunday = 1 << ((PERIODS - 1) * DAYS_PER_WEEK + SUNDAY);
        assert_eq!(Horizon::WholeTimetable.moved_forward(last_sunday, 1), 1 << ((PERIODS - 1) * DAYS_PER_WEEK));
        assert_eq!(Horizon::WholeTimetable.moved_forward(1 << SUNDAY, 0), 1 << SUNDAY);
        assert_eq!(Horizon::FourWeeks.moved_forward(1 << 6, 0), 1 << 6);
    }
}
