// The days a journey or one of its trains leaves on, as the connection panel says them, in the interface's language.
import { dateName, dayMonthName, t, weekdayName } from './i18n.js';
import { HORIZONS } from './query.js';

const WEEK_DAYS = 7;
// Below this, consecutive days are listed rather than written as a range
const MIN_RANGE_LENGTH = 3;

/**
 * "Departs Mon–Fri · within the next 4 weeks", "Departs daily · …", or without a weekday pattern its next dates,
 * "Departs only Fri, Dec 4 · Fri, Dec 11 and 3 more days · …". runningDays is the server's { weekdays (ISO,
 * 1 = Monday, ascending), dayCount, dates (the next few, ISO), lastDate }. estimated: a train of the journey has no
 * dates published (#259), so its dates would only be worked out from its weekdays: "Usually departs Mon, Wed, Fri (no
 * dates published)". horizon is the search's (#274): over the next 4 weeks the days are only those, and it says so.
 */
export function runningDaysText({ weekdays, dayCount, dates }, estimated = false, horizon = HORIZONS.fourWeeks) {
    if (estimated && weekdays.length > 0) return t('journey.usuallyDeparts', { days: estimatedDays(weekdays) });
    const text = datedDaysText(weekdays, dayCount, dates);
    return horizon === HORIZONS.fourWeeks ? `${text} · ${t('journey.withinHorizon')}` : text;
}

function datedDaysText(weekdays, dayCount, dates) {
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
export function trainDaysText({ weekdays, dayCount, dates, lastDate }, estimated = false) {
    if (estimated && weekdays.length > 0) return t('journey.usually', { days: estimatedDays(weekdays) });
    if (weekdays.length === 0) return datesText('journey.onlyDates', dates, dayCount);
    const days = weekdays.length === WEEK_DAYS ? t('journey.daily') : weekdayPattern(weekdays);
    return `${days} · ${dayMonthName(dates[0])} – ${dayMonthName(lastDate)}`;
}

/** "daily" or the weekday pattern, inside a sentence about days that are not published. */
function estimatedDays(weekdays) {
    return weekdays.length === WEEK_DAYS ? t('journey.dailyInSentence') : weekdayPattern(weekdays);
}

/** The dates in the message of key, and how many more days there are. */
function datesText(key, dates, dayCount) {
    const listed = t(key, { dates: dates.map(dateName).join(' · ') });
    const more = dayCount - dates.length;
    return more > 0 ? `${listed} ${t('journey.moreDays', { count: more })}` : listed;
}

/**
 * Whether the panel lists each train's days: only when the journey's own line leaves the traveller looking them up,
 * because it runs on no weekday pattern or on no common day. A regular journey stays one line; one
 * with estimated days lists them, so the traveller sees which train is the estimate (#259).
 */
export function showsTrainDays(station) {
    return station.hasCommonDay === false || station.runningDays?.weekdays.length === 0 || hasEstimatedDays(station);
}

/** Whether a train of the journey has estimated days (#259). */
export function hasEstimatedDays(station) {
    return station.legs?.some(leg => leg.daysEstimated === true) ?? false;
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
