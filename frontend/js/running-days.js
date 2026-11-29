// The journey's running days as the connection panel says them, in the interface's language.
import { t, weekdayName } from './i18n.js';

const WEEK_DAYS = 7;
// Below this, consecutive days are listed rather than written as a range
const MIN_RANGE_LENGTH = 3;

/**
 * "Runs Mon–Fri", "Runs Sat, Sun", "Runs daily", or "Irregular: 2 days in the timetable" without a weekday
 * pattern. runningDays is the journey's { weekdays (ISO, 1 = Monday, ascending), dayCount }.
 */
export function runningDaysText({ weekdays, dayCount }) {
    if (weekdays.length === 0) return t('journey.irregular', { count: dayCount });
    if (weekdays.length === WEEK_DAYS) return t('journey.runsDaily');
    return t('journey.runsOn', { days: weekdayPattern(weekdays) });
}

function weekdayPattern(weekdays) {
    const parts = [];
    let start = 0;
    while (start < weekdays.length) {
        let end = start;
        while (end + 1 < weekdays.length && weekdays[end + 1] === weekdays[end] + 1) end++;
        if (end - start + 1 >= MIN_RANGE_LENGTH) {
            parts.push(`${weekdayName(weekdays[start])}–${weekdayName(weekdays[end])}`);
        } else {
            parts.push(...weekdays.slice(start, end + 1).map(weekdayName));
        }
        start = end + 1;
    }
    return parts.join(', ');
}
