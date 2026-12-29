//! GTFS times and dates as the server counts them (Java's `GtfsTime`, `LocalDate`'s epoch days).

pub const SECONDS_PER_MINUTE: i32 = 60;
const MINUTES_PER_HOUR: i32 = 60;
pub const MINUTES_PER_DAY: i32 = 24 * MINUTES_PER_HOUR;
pub const SECONDS_PER_DAY: i32 = MINUTES_PER_DAY * SECONDS_PER_MINUTE;
/// Departure or arrival seconds of an event without a leg there.
pub const NO_LEG: i32 = -1;
// A difference below this is a wrap past midnight
const OVERNIGHT_WRAP_THRESHOLD_MINUTES: i32 = -60;

/// Minutes from one time to the other as a clock without seconds shows them, so legs and waits add up to the whole
/// journey's; a day added if it falls more than an hour back (overnight wrap).
pub fn diff_minutes(from_seconds: i32, to_seconds: i32) -> i32 {
    let minutes = to_seconds.div_euclid(SECONDS_PER_MINUTE) - from_seconds.div_euclid(SECONDS_PER_MINUTE);
    if minutes < OVERNIGHT_WRAP_THRESHOLD_MINUTES { minutes + MINUTES_PER_DAY } else { minutes }
}

/// How many service days after the arriving train's a train with this departure runs, if it is the first to leave after
/// the arrival: 1 after a wait past midnight, less than 0 if it left on an earlier service day.
pub fn days_to_departure(arrival_seconds: i32, departure_seconds: i32) -> i32 {
    -(departure_seconds - arrival_seconds).div_euclid(SECONDS_PER_DAY)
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

// Howard Hinnant's algorithm for the proleptic Gregorian calendar
fn days_from_civil(year: i32, month: i32, day: i32) -> i32 {
    let year = if month <= 2 { year - 1 } else { year };
    let era = year.div_euclid(400);
    let year_of_era = year - era * 400;
    let day_of_year = (153 * (month + if month > 2 { -3 } else { 9 }) + 2) / 5 + day - 1;
    let day_of_era = year_of_era * 365 + year_of_era / 4 - year_of_era / 100 + day_of_year;
    era * 146_097 + day_of_era - 719_468
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_date_is_its_epoch_day() {
        assert_eq!(parse_date("1970-01-01"), Ok(0));
        assert_eq!(parse_date("2026-12-19"), Ok(20_806));
        assert_eq!(parse_date("1969-12-31"), Ok(-1));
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
}
