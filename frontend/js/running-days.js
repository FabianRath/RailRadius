// The days a journey or one of its trains leaves on, as the connection panel says them, in the interface's language.
import { dateName, dayMonthName, t, weekdayName } from './i18n.js';
import { fmtClock, gtfsMinutes, MINUTES_PER_DAY } from './util.js';

const WEEK_DAYS = 7;
// Below this, consecutive days are listed rather than written as a range
const MIN_RANGE_LENGTH = 3;

/**
 * "Departs Mon–Fri", "Departs Sat, Sun", "Departs daily", or without a weekday pattern its next dates, "Departs only
 * Fri, Dec 4 · Fri, Dec 11 and 3 more days". runningDays is the server's { weekdays (ISO, 1 = Monday, ascending),
 * dayCount, dates (the next few, ISO), lastDate }.
 */
export function runningDaysText({ weekdays, dayCount, dates }) {
    if (weekdays.length === 0) return datesText('journey.departsOnDates', dates, dayCount);
    if (weekdays.length === WEEK_DAYS) return t('journey.departsDaily');
    return t('journey.departsOn', { days: weekdayPattern(weekdays) });
}

/**
 * A train's days under it, without "Departs" so the line fits beside its calendar icon, with its first and last day
 * after a weekday pattern: "Sat, Sun · Dec 13 – Mar 14", "Daily · Nov 29 – Dec 12", or "Only Fri, Dec 4 · Fri,
 * Dec 11". The pattern alone hides that trains of a journey run in different periods, such as before and after a
 * timetable change.
 */
export function trainDaysText({ weekdays, dayCount, dates, lastDate }) {
    if (weekdays.length === 0) return datesText('journey.onlyDates', dates, dayCount);
    const days = weekdays.length === WEEK_DAYS ? t('journey.daily') : weekdayPattern(weekdays);
    return `${days} · ${dayMonthName(dates[0])} – ${dayMonthName(lastDate)}`;
}

/** The dates in the message of key, and how many more days there are. */
function datesText(key, dates, dayCount) {
    const listed = t(key, { dates: dates.map(dateName).join(' · ') });
    const more = dayCount - dates.length;
    return more > 0 ? `${listed} ${t('journey.moreDays', { count: more })}` : listed;
}

/**
 * Whether the panel lists each train's days: only when the journey's own line leaves the traveller looking them up,
 * because it runs on no weekday pattern or on no common day. A regular journey stays one line.
 */
export function showsTrainDays(station) {
    return station.hasCommonDay === false || station.runningDays?.weekdays.length === 0;
}

/** "Arrives the next day" or "Arrives 2 days later" for a journey that ends dayOffset days after it leaves. */
export function arrivalDayText(dayOffset) {
    return dayOffset > 0 ? t('journey.arrivesLater', { count: dayOffset }) : '';
}

/**
 * The journey's departure and arrival clock times as its header shows them, and how many days after the first train
 * leaves it arrives, which the panel says in words rather than as "+1". Each train's times count from its own service
 * day, so the last train's arrival alone misses a day crossed at a change.
 */
export function journeyTimes(departureTime, durationMinutes) {
    const departureMinutes = gtfsMinutes(departureTime) % MINUTES_PER_DAY;
    const arrivalMinutes = departureMinutes + durationMinutes;
    return {
        departure: fmtClock(departureMinutes),
        arrival: fmtClock(arrivalMinutes),
        arrivalDayOffset: Math.floor(arrivalMinutes / MINUTES_PER_DAY)
    };
}

/** "Next day" or "2 days later": what the "+1" beside a time means. */
export function laterDayText(dayOffset) {
    return t('journey.laterDay', { count: dayOffset });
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
