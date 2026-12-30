//! Running days: a service's exact days ([`ServiceDays`]) and the masks a search compares them as, per horizon (#274).
//! Their Java counterparts: `ServiceDays`, `DayPatterns`, `SearchHorizon`, `NetworkMode`.

use crate::search::common::bits_of;
use crate::time::clock_change_days;

/// The days, and so the dates, a word of bits holds.
pub const DAYS_PER_WORD: u32 = u64::BITS;
const WORD_DAYS: i32 = DAYS_PER_WORD as i32;

/// The days a GTFS service runs, as a bitset over epoch days: bit j of `words[i]` is epoch day
/// `(first_word + i) * 64 + j`. `every_day` marks a trip whose feed has no calendar: it runs on every day, has no
/// words (Java's `EVERY_DAY`, compared by identity there).
#[derive(Clone)]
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

    /// The epoch days, ascending; none for an every-day service.
    pub fn epoch_days(&self) -> impl Iterator<Item = i32> + '_ {
        self.words.iter().enumerate().flat_map(move |(i, &word)| {
            let base = (self.first_word + i as i32) * WORD_DAYS;
            bits_of(0, word).map(move |bit| base + bit as i32)
        })
    }

    /// The 64 days from the epoch day on, a bit per day.
    pub fn dates_from(&self, epoch_day: i32) -> u64 {
        if self.every_day {
            return u64::MAX;
        }
        bits_from(epoch_day, |word| self.word_at(word))
    }

    /// The 64 days from [`PAST_DAYS`] before today on, of those before today only the last few.
    pub fn recent_dates(&self, today: i32, past_days: i32) -> u64 {
        self.dates_from(today - PAST_DAYS) & u64::MAX << (PAST_DAYS - past_days)
    }

    fn word_at(&self, word: i32) -> u64 {
        let i = word - self.first_word;
        if i >= 0 && (i as usize) < self.words.len() { self.words[i as usize] } else { 0 }
    }
}

/// How far ahead a search looks for the days its trains run (#274).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Horizon {
    #[default]
    FourWeeks,
    WholeTimetable,
}

/// How many days from today on the default horizon tells apart, one bit per date, after those of [`PAST_DAYS`].
pub const HORIZON_DAYS: i32 = 28;
/// How many days before today a train can have set off on that is still caught today, or later (#445). It leaves such a
/// day's midnight behind for each of them; no train of our feeds is under way for longer (Java's `PastDays`).
pub const PAST_DAYS: i32 = 4;
const HORIZON_ALL: u64 = (1 << (PAST_DAYS + HORIZON_DAYS)) - 1;
pub const DAYS_PER_WEEK: i32 = 7;
const WEEKS_PER_PERIOD: i32 = 6;
const PERIODS: i32 = 9;
const DAYS_PER_PERIOD: i32 = DAYS_PER_WEEK * WEEKS_PER_PERIOD;
const PERIOD_HORIZON_DAYS: i32 = PERIODS * DAYS_PER_PERIOD;
// 1970-01-01, epoch day 0, was a Thursday
const EPOCH_WEEKDAY: i32 = 3;
const SUNDAY: i32 = 6;
const PERIOD_ALL: u64 = (1 << (PERIODS * DAYS_PER_WEEK)) - 1;
const MONDAYS: u64 = {
    let mut mask = 0;
    let mut period = 0;
    while period < PERIODS {
        mask |= 1 << (period * DAYS_PER_WEEK);
        period += 1;
    }
    mask
};
const SUNDAYS: u64 = MONDAYS << SUNDAY;

impl Horizon {
    /// The horizon a request names as `4w` or `all`; four weeks when it names none.
    pub fn parse(name: &str) -> Result<Horizon, String> {
        match name {
            "4w" => Ok(Horizon::FourWeeks),
            "all" => Ok(Horizon::WholeTimetable),
            _ => Err("The horizon must be 4w or all".to_string()),
        }
    }

    /// On how many days from today on a journey can begin.
    pub fn days_ahead(self) -> u32 {
        match self {
            Horizon::FourWeeks => HORIZON_DAYS as u32,
            Horizon::WholeTimetable => PERIOD_HORIZON_DAYS as u32,
        }
    }

    /// The search's day mask of the service's days as of today and of as many days before it: a bit per date of the 4
    /// weeks, or per weekday of each 6-week period of the whole timetable.
    pub fn mask(self, days: &ServiceDays, today: i32, past_days: i32) -> u64 {
        match self {
            Horizon::FourWeeks => days.recent_dates(today, past_days) & HORIZON_ALL,
            Horizon::WholeTimetable => {
                if days.every_day {
                    return PERIOD_ALL;
                }
                days.epoch_days().filter(|&day| day >= today - past_days)
                    .fold(0, |mask, day| mask | period_bit(day, today))
            }
        }
    }

    /// The mask as if every day ran `day_shift` days later, such as 1 for a wait past midnight, or earlier if it is
    /// negative. Days that leave the horizon are lost. The days of which one so moved is in a mask are the mask moved by
    /// `-day_shift`.
    #[inline(always)]
    pub fn moved(self, mask: u64, day_shift: i32) -> u64 {
        match self {
            Horizon::FourWeeks if day_shift < 0 => mask >> -day_shift,
            Horizon::FourWeeks => (mask << day_shift) & HORIZON_ALL,
            Horizon::WholeTimetable => (0..day_shift.abs()).fold(mask, |mask, _| {
                if day_shift < 0 {
                    // A Monday becomes the Sunday of its own period and of the one before
                    mask >> 1 | (mask & MONDAYS) << SUNDAY
                } else {
                    // A Sunday becomes the Monday of its own period and of the next one
                    let sundays = mask & SUNDAYS;
                    ((mask & !SUNDAYS) << 1) | (sundays >> SUNDAY) | ((sundays << 1) & PERIOD_ALL)
                }
            }),
        }
    }
}

/// The bit of a day, none before the past days of today, in a mask of the whole timetable: of its weekday in its 6-week
/// period; none after the last period.
pub fn period_bit(day: i32, today: i32) -> u64 {
    let periods_start = today - weekday(today);
    // A day of the week before today's counts as that weekday of the first period, as a Monday's day before does (moved)
    let offset = if day < periods_start { day + DAYS_PER_WEEK } else { day } - periods_start;
    if offset >= PERIOD_HORIZON_DAYS {
        return 0;
    }
    1 << (offset / DAYS_PER_PERIOD * DAYS_PER_WEEK + offset % DAYS_PER_WEEK)
}

/// The 64 bits from the position on of bits given in words by their place, which may lie before the first.
#[inline(always)]
pub fn bits_from(position: i32, word_at: impl Fn(i32) -> u64) -> u64 {
    let (word, bit) = (position.div_euclid(WORD_DAYS), position.rem_euclid(WORD_DAYS));
    let low = word_at(word) >> bit;
    if bit == 0 { low } else { low | word_at(word + 1) << (WORD_DAYS - bit) }
}

/// How a search's day masks move from the train one arrives with to the one that leaves some service days later or
/// earlier.
#[derive(Clone, Copy, Default)]
pub struct DayMoves {
    horizon: Horizon,
    // Which bit is of the day on which the clocks change, if it is within the 4 weeks (#444). The masks of the whole
    // timetable have no dates: there only the dates a journey is counted and shown on leave the night out
    clock_change: Option<i32>,
}

impl DayMoves {
    pub fn new(horizon: Horizon, today: i32) -> DayMoves {
        let first_day = today - PAST_DAYS;
        let first = || clock_change_days(first_day..today + HORIZON_DAYS).next();
        let clock_change = if horizon == Horizon::FourWeeks { first().map(|day| day - first_day) } else { None };
        DayMoves { horizon, clock_change }
    }

    /// [`Horizon::moved`] without the days on which the clocks change between the two trains' service days: these are
    /// 23 or 25 hours apart then, not 24, so the wait is not the one the times say.
    #[inline(always)]
    pub fn moved(self, mask: u64, day_shift: i32) -> u64 {
        if day_shift == 0 {
            return mask;
        }
        let moved = self.horizon.moved(mask, day_shift);
        self.clock_change.map_or(moved, |day| moved & !days_across(day, day_shift))
    }
}

/// The days of the other train, as bits, with which it and the one `day_shift` days before it run on two sides of the
/// start of `day`.
fn days_across(day: i32, day_shift: i32) -> u64 {
    let first = day + day_shift.min(0);
    (first..first + day_shift.abs()).filter(|day| (0..WORD_DAYS).contains(day)).fold(0, |days, day| days | 1 << day)
}

/// Monday 0 to Sunday 6.
pub fn weekday(epoch_day: i32) -> i32 {
    (epoch_day + EPOCH_WEEKDAY).rem_euclid(DAYS_PER_WEEK)
}

/// Which trips a search rides (#280): live only current sources, theoretical also expired feeds' trips on their
/// rolling calendar. The network reach (#281) is searched on the server only, so the engine has no mode for it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Mode {
    Live,
    Theoretical,
}

const THEORETICAL_BIT: u8 = 0b100;
const CLOCK_PHASE_SHIFT: u32 = 3;
const TIER_BITS: u8 = 0b11;
const EXACT_TIER: u8 = 0;

impl Mode {
    pub fn parse(name: &str) -> Result<Mode, String> {
        match name {
            "live" => Ok(Mode::Live),
            "theoretical" => Ok(Mode::Theoretical),
            "network" => Err("No timed search in the network mode".to_string()),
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

/// Which clocks show summer time while the trip runs, its feed's, the reference clock or both (Java's `ClockPhase`,
/// #395): a trip of another phase with the same times is another train, an hour before or after it.
pub fn clock_phase(quality_bits: u8) -> u8 {
    quality_bits >> CLOCK_PHASE_SHIFT
}

/// Whether a trip's days are estimated: not an exact feed's, or a theoretical trip's made-up calendar (#259, #280).
pub fn is_estimated(quality_bits: u8) -> bool {
    quality_bits & TIER_BITS != EXACT_TIER || is_theoretical(quality_bits)
}

/// The distinct days of the store's trips from their columns: each pattern's first word, its words as CSR
/// (`word_start` has one more entry than there are patterns), and the patterns that are every day, as Java's
/// `DayPatterns.writeTo` lays them out.
#[cfg(not(target_arch = "wasm32"))]
pub fn day_patterns(first_words: &[i32], word_start: &[i32], words: &[u64], every_day_patterns: &[i32])
                    -> Vec<ServiceDays> {
    let mut patterns: Vec<ServiceDays> = first_words.iter().zip(word_start.windows(2))
        .map(|(&first_word, range)| ServiceDays::new(first_word, words[range[0] as usize..range[1] as usize].to_vec()))
        .collect();
    for &pattern in every_day_patterns {
        patterns[pattern as usize] = ServiceDays::every_day();
    }
    patterns
}

#[cfg(test)]
mod tests {
    use super::*;

    fn days_of(epoch_days: &[i32]) -> ServiceDays {
        let first_word = epoch_days[0].div_euclid(64);
        let mut words = vec![0; (epoch_days[epoch_days.len() - 1].div_euclid(64) - first_word + 1) as usize];
        epoch_days.iter().for_each(|day| words[(day.div_euclid(64) - first_word) as usize] |= 1 << day.rem_euclid(64));
        ServiceDays::new(first_word, words)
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
        assert_eq!(Horizon::FourWeeks.mask(&days, 1000, 0), (1 | 1 << 27) << PAST_DAYS);
        // With the days before today from which a night train may still run
        assert_eq!(Horizon::FourWeeks.mask(&days, 1000, 1), (1 | 1 << 27) << PAST_DAYS | 1 << (PAST_DAYS - 1));
        assert_eq!(Horizon::FourWeeks.mask(&days, 1002, 2), 0b100 | 1 << (PAST_DAYS + 25) | 1 << (PAST_DAYS + 26));
        assert_eq!(Horizon::FourWeeks.moved(1 << (PAST_DAYS + 27) | 1, 1), 2);
        assert_eq!(Horizon::FourWeeks.moved(1 | 1 << 5, -2), 1 << 3);
    }

    #[test]
    fn whole_timetable_sunday_moves_to_both_mondays_and_back() {
        let (sunday, monday) = (1 << SUNDAY, 1 << DAYS_PER_WEEK);
        assert_eq!(Horizon::WholeTimetable.moved(sunday, 1), 1 | monday);
        // The day before a period's first Monday is its own Sunday or the one of the period before
        assert_eq!(Horizon::WholeTimetable.moved(monday, -1), sunday | sunday << DAYS_PER_WEEK);
        assert_eq!(Horizon::WholeTimetable.moved(1 << 2, -2), 1);
    }

    #[test]
    fn the_days_that_move_into_a_mask_are_the_mask_moved_back() {
        for (horizon, days) in
            [(Horizon::FourWeeks, PAST_DAYS + HORIZON_DAYS), (Horizon::WholeTimetable, PERIODS * DAYS_PER_WEEK)] {
            for (day_shift, into) in (-3..=3).flat_map(|shift| (0..days).map(move |into| (shift, into))) {
                let expected = (0..days).filter(|&day| horizon.moved(1 << day, day_shift) & 1 << into != 0);
                let expected = expected.fold(0, |mask, day| mask | 1 << day);
                assert_eq!(horizon.moved(1 << into, -day_shift), expected, "{day_shift} into {into}");
            }
        }
    }

    #[test]
    fn no_day_moves_over_a_clock_change() {
        // 2027-03-28 is 10 days after
        let moves = DayMoves::new(Horizon::FourWeeks, 20_895);
        let (change, days) = (PAST_DAYS + 10, 0..PAST_DAYS + HORIZON_DAYS);
        for day_shift in -3..=3 {
            for day in days.clone() {
                let other = day + day_shift;
                let stays = (day < change) == (other < change) && days.contains(&other);
                let expected = if stays { 1 << other } else { 0 };
                assert_eq!(moves.moved(1 << day, day_shift), expected, "{day} by {day_shift}");
                // And back, as the search asks which arrivals a departure waits for
                assert_eq!(moves.moved(expected, -day_shift), if expected == 0 { 0 } else { 1 << day });
            }
        }
        // None in the 4 weeks, and the whole timetable's masks have no dates
        for (horizon, today) in [(Horizon::FourWeeks, 20_910), (Horizon::WholeTimetable, 20_895)] {
            for day_shift in -3..=3 {
                assert_eq!(DayMoves::new(horizon, today).moved(1 << 10, day_shift), horizon.moved(1 << 10, day_shift));
            }
        }
    }

    // 2026-01-01, a Thursday: the periods start on Monday 2025-12-29
    const THURSDAY: i32 = 20_454;

    #[test]
    fn whole_timetable_mask_has_a_bit_per_weekday_of_each_period_from_today() {
        // Thursday and Monday of period 0, Monday of period 1
        let days = days_of(&[THURSDAY, THURSDAY + 4, THURSDAY + 39]);
        assert_eq!(Horizon::WholeTimetable.mask(&days, THURSDAY, 0), 1 << 3 | 1 | 1 << DAYS_PER_WEEK);
        // The day before today, and the Monday after the last period
        let outside = days_of(&[THURSDAY - 1, THURSDAY - 3 + PERIOD_HORIZON_DAYS]);
        assert_eq!(Horizon::WholeTimetable.mask(&outside, THURSDAY, 0), 0);
        // For a night train that day counts too, and on a Monday the Sunday before as the first period's
        assert_eq!(Horizon::WholeTimetable.mask(&outside, THURSDAY, 1), 1 << 2);
        assert_eq!(Horizon::WholeTimetable.mask(&days_of(&[THURSDAY - 4]), THURSDAY - 3, 1), 1 << SUNDAY);
    }

    #[test]
    fn a_service_without_calendar_runs_on_every_day_of_the_horizon() {
        let days = Horizon::FourWeeks.mask(&ServiceDays::every_day(), THURSDAY, 0);
        assert_eq!((days.count_ones(), days.trailing_zeros()), (HORIZON_DAYS as u32, PAST_DAYS as u32));
        assert_eq!(Horizon::FourWeeks.mask(&ServiceDays::every_day(), THURSDAY, PAST_DAYS), HORIZON_ALL);
        assert_eq!(Horizon::WholeTimetable.mask(&ServiceDays::every_day(), THURSDAY, 0), PERIOD_ALL);
    }

    #[test]
    fn the_last_periods_sunday_moves_only_to_its_own_monday_and_no_shift_keeps_the_mask() {
        let last_sunday = 1 << ((PERIODS - 1) * DAYS_PER_WEEK + SUNDAY);
        assert_eq!(Horizon::WholeTimetable.moved(last_sunday, 1), 1 << ((PERIODS - 1) * DAYS_PER_WEEK));
        assert_eq!(Horizon::WholeTimetable.moved(1 << SUNDAY, 0), 1 << SUNDAY);
        assert_eq!(Horizon::FourWeeks.moved(1 << 6, 0), 1 << 6);
    }
}
