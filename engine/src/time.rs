//! GTFS times and dates as the server counts them (Java's `GtfsTime`, `LocalDate`'s epoch days).

pub const SECONDS_PER_MINUTE: i32 = 60;
const MINUTES_PER_HOUR: i32 = 60;
const MINUTES_PER_DAY: i32 = 24 * MINUTES_PER_HOUR;
pub const SECONDS_PER_DAY: i32 = MINUTES_PER_DAY * SECONDS_PER_MINUTE;
/// Departure or arrival seconds of an event without a leg there.
pub const NO_LEG: i32 = -1;
// A difference below this is a wrap past midnight
const OVERNIGHT_WRAP_THRESHOLD_MINUTES: i32 = -60;
/// The longest gap that [`diff_minutes`] counts as crossing midnight.
pub const MAX_OVERNIGHT_GAP_SECONDS: i32 = SECONDS_PER_DAY + (OVERNIGHT_WRAP_THRESHOLD_MINUTES - 1) * SECONDS_PER_MINUTE;

/// Minutes from one time to the other as a clock without seconds shows them, so legs and waits add up to the whole
/// journey's; a day added if it falls more than an hour back (overnight wrap).
pub fn diff_minutes(from_seconds: i32, to_seconds: i32) -> i32 {
    let minutes = to_seconds.div_euclid(SECONDS_PER_MINUTE) - from_seconds.div_euclid(SECONDS_PER_MINUTE);
    if minutes < OVERNIGHT_WRAP_THRESHOLD_MINUTES { minutes + MINUTES_PER_DAY } else { minutes }
}

/// `2h 5m` or `45m`; a negative duration is `0m`.
pub fn format_duration(minutes: i32) -> String {
    let clamped = minutes.max(0);
    let (hours, rest) = (clamped / MINUTES_PER_HOUR, clamped % MINUTES_PER_HOUR);
    if hours > 0 { format!("{hours}h {rest}m") } else { format!("{rest}m") }
}

/// The epoch day of a `yyyy-mm-dd` date.
pub fn parse_date(text: &str) -> Result<i32, String> {
    let invalid = || format!("Not a date: {text}");
    let mut parts = text.split('-');
    let mut next = || parts.next().and_then(|part| part.parse::<i32>().ok()).ok_or_else(invalid);
    let (year, month, day) = (next()?, next()?, next()?);
    if !(1..=12).contains(&month) || !(1..=31).contains(&day) {
        return Err(invalid());
    }
    Ok(days_from_civil(year, month, day))
}

/// `yyyy-mm-dd` of an epoch day.
pub fn format_date(epoch_day: i32) -> String {
    let (year, month, day) = civil_from_days(epoch_day);
    format!("{year:04}-{month:02}-{day:02}")
}

// Howard Hinnant's algorithms for the proleptic Gregorian calendar
fn days_from_civil(year: i32, month: i32, day: i32) -> i32 {
    let year = if month <= 2 { year - 1 } else { year };
    let era = year.div_euclid(400);
    let year_of_era = year - era * 400;
    let day_of_year = (153 * (month + if month > 2 { -3 } else { 9 }) + 2) / 5 + day - 1;
    let day_of_era = year_of_era * 365 + year_of_era / 4 - year_of_era / 100 + day_of_year;
    era * 146_097 + day_of_era - 719_468
}

fn civil_from_days(epoch_day: i32) -> (i32, i32, i32) {
    let days = epoch_day + 719_468;
    let era = days.div_euclid(146_097);
    let day_of_era = days - era * 146_097;
    let year_of_era = (day_of_era - day_of_era / 1460 + day_of_era / 36_524 - day_of_era / 146_096) / 365;
    let day_of_year = day_of_era - (365 * year_of_era + year_of_era / 4 - year_of_era / 100);
    let month_index = (5 * day_of_year + 2) / 153;
    let day = day_of_year - (153 * month_index + 2) / 5 + 1;
    let month = if month_index < 10 { month_index + 3 } else { month_index - 9 };
    let year = year_of_era + era * 400 + if month <= 2 { 1 } else { 0 };
    (year, month, day)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dates_round_trip_through_epoch_days() {
        assert_eq!(parse_date("1970-01-01"), Ok(0));
        assert_eq!(parse_date("2026-12-19"), Ok(20_806));
        assert_eq!(format_date(20_806), "2026-12-19");
        assert_eq!(format_date(-1), "1969-12-31");
    }

    #[test]
    fn diff_minutes_wraps_past_midnight() {
        assert_eq!(diff_minutes(23 * 3600 + 50 * 60, 10 * 60), 20);
        assert_eq!(diff_minutes(600, 0), -10);
    }

    #[test]
    fn diff_minutes_counts_clock_minutes_so_parts_add_up_to_the_whole() {
        // 08:00:00 - 08:04:30 - 08:05:00 - 08:09:30
        let times = [28_800, 29_070, 29_100, 29_370];
        let parts: i32 = times.windows(2).map(|pair| diff_minutes(pair[0], pair[1])).sum();
        assert_eq!(parts, 9);
        assert_eq!(parts, diff_minutes(times[0], times[3]));
        assert_eq!(diff_minutes(86_370, 30), 1);
    }

    #[test]
    fn durations_read_as_hours_and_minutes() {
        assert_eq!(format_duration(125), "2h 5m");
        assert_eq!(format_duration(45), "45m");
        assert_eq!(format_duration(-3), "0m");
    }
}
