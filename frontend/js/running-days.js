// The days a journey or one of its trains leaves on, as the connection panel says them, and the day a timetable ended, in
// the interface's language.
import { dateName, dayMonthName, fullDateName, regionName, t, weekdayName } from './i18n.js';
import { HORIZONS } from './query.js';

const WEEK_DAYS = 7;
const DAY_MS = 24 * 60 * 60 * 1000;
// The days a search looks ahead with the four weeks' horizon, today included (SearchHorizon.FOUR_WEEKS_DAYS)
export const FOUR_WEEKS_DAYS = 28;
// How far ahead a date's name, which has no year, means one day only; a timetable can run for years
const YEAR_DAYS = 365;
// The clock the timetables' days are compared on (GtfsTime.REFERENCE_ZONE), whatever the visitor's own
const TIMETABLE_TIME_ZONE = 'Europe/Berlin';
// Below this, consecutive days are listed rather than written as a range
const MIN_RANGE_LENGTH = 3;

/**
 * "Departs Mon–Fri · within the next 4 weeks", "Departs daily · …", or without a weekday pattern its next dates,
 * "Departs only Fri, Dec 4 · Fri, Dec 11 and 3 more days · …". A weekday pattern holds on at least half of its dates
 * only, so the text also says where it fails: "Departs daily from Mon, Dec 28 until Sat, Jan 9, except Fri, Jan 1 and
 * 2 more days · …". Over the whole timetable it says until when, if that is within a year. runningDays is the server's
 * { weekdays (ISO, 1 = Monday, ascending), dayCount, dates (the next few, ISO), lastDate }. estimated: a train of the
 * journey has no dates published (#259), so its dates would only be worked out from its weekdays: "Usually departs
 * Mon, Wed, Fri (no dates published)". horizon is the search's (#274): over the next 4 weeks the days are only those,
 * and it says so. today is an ISO date.
 */
export function runningDaysText(runningDays, estimated = false, horizon = HORIZONS.fourWeeks, today = timetableToday()) {
    const { weekdays, dayCount, dates } = runningDays;
    if (estimated && weekdays.length > 0) return t('journey.usuallyDeparts', { days: estimatedDays(weekdays) });
    const inFourWeeks = horizon === HORIZONS.fourWeeks;
    const firstDay = inFourWeeks ? firstDayOfFourWeeks(runningDays, epochDay(today)) : epochDay(today);
    const text = weekdays.length === 0
        ? datesText('journey.departsOnDates', dates, dayCount)
        : patternText(runningDays, firstDay, firstDay + (inFourWeeks ? FOUR_WEEKS_DAYS : YEAR_DAYS) - 1);
    return inFourWeeks ? `${text} · ${t('journey.withinHorizon')}` : text;
}

/**
 * The 4 weeks' first day on the dates the journey leaves on. The server searches 4 weeks of service days, and a train
 * leaving at 24:24, or in another time zone, leaves a day after or before its own; then the summary reaches past the 4
 * weeks from today, and today would wrongly look like a day without it.
 */
function firstDayOfFourWeeks({ dates, lastDate }, todayDay) {
    if (epochDay(dates[0]) < todayDay) return todayDay - 1;
    return epochDay(lastDate) >= todayDay + FOUR_WEEKS_DAYS ? todayDay + 1 : todayDay;
}

/** The weekday pattern, from and until when it holds if not on all days searched, and its exceptions in between. */
function patternText(runningDays, firstSearchedDay, lastSearchedDay) {
    const { weekdays, dates, lastDate } = runningDays;
    const parts = [weekdays.length === WEEK_DAYS
        ? t('journey.departsDaily') : t('journey.departsOn', { days: weekdayPattern(weekdays) })];
    if (patternDays(weekdays, firstSearchedDay, epochDay(dates[0]) - 1).length > 0) {
        parts.push(t('journey.fromDate', { date: dateName(dates[0]) }));
    }
    if (patternDays(weekdays, epochDay(lastDate) + 1, lastSearchedDay).length > 0) {
        parts.push(t('journey.untilDate', { date: dateName(lastDate) }));
    }
    return parts.join(' ') + exceptionsText(runningDays);
}

/**
 * ", except Fri, Dec 25 and 2 more days" for the days of the weekday pattern on which it doesn't run, between its first
 * and last day. The server names only the next few days it runs, so an exception after those is known by its number
 * alone, and a day off the pattern after them hides one.
 */
function exceptionsText({ weekdays, dayCount, dates, lastDate }) {
    const firstDay = epochDay(dates[0]);
    const lastListedDay = epochDay(dates.at(-1));
    const listed = new Set(dates.map(epochDay));
    const named = patternDays(weekdays, firstDay, lastListedDay).filter(day => !listed.has(day));
    const expectedLater = patternDays(weekdays, lastListedDay + 1, epochDay(lastDate)).length;
    const more = Math.max(0, expectedLater - (dayCount - dates.length));
    if (named.length === 0) return more > 0 ? `, ${t('journey.exceptDays', { count: more })}` : '';
    const text = `, ${t('journey.exceptDates', { dates: named.map(day => dateName(isoDate(day))).join(' · ') })}`;
    return more > 0 ? `${text} ${t('journey.moreExceptDays', { count: more })}` : text;
}

/** The days from first to last, both included, that fall on one of the weekdays; days are counted from 1970-01-01. */
function patternDays(weekdays, first, last) {
    const days = [];
    for (let day = first; day <= last; day++) {
        if (weekdays.includes(isoWeekday(day))) days.push(day);
    }
    return days;
}

function epochDay(date) {
    return Date.parse(date) / DAY_MS;
}

function isoDate(day) {
    return new Date(day * DAY_MS).toISOString().slice(0, 'YYYY-MM-DD'.length);
}

/** The ISO date so many days after one. */
export function daysLater(date, days) {
    return isoDate(epochDay(date) + days);
}

function isoWeekday(day) {
    return new Date(day * DAY_MS).getUTCDay() || WEEK_DAYS;
}

/** Today as an ISO date on the timetables' clock. */
export function timetableToday() {
    // Canadian English writes a date as ISO does
    return new Intl.DateTimeFormat('en-CA', { timeZone: TIMETABLE_TIME_ZONE }).format(new Date());
}

/**
 * A train's days under it, without "Departs" so the line fits beside its calendar icon, with its first and last day
 * after a weekday pattern: "Sat, Sun · Dec 13 – Mar 14", "Daily · Nov 29 – Jan 12, except Fri, Dec 25", or "Only
 * Fri, Dec 4 · Fri, Dec 11". The pattern alone hides that trains of a journey run in different periods, such as before
 * and after a timetable change. The exceptions come last, as a range after them would read as one of them.
 */
export function trainDaysText(runningDays, estimated = false) {
    const { weekdays, dayCount, dates, lastDate } = runningDays;
    if (estimated && weekdays.length > 0) return t('journey.usually', { days: estimatedDays(weekdays) });
    if (weekdays.length === 0) return datesText('journey.onlyDates', dates, dayCount);
    const days = weekdays.length === WEEK_DAYS ? t('journey.daily') : weekdayPattern(weekdays);
    return `${days} · ${dayMonthName(dates[0])} – ${dayMonthName(lastDate)}${exceptionsText(runningDays)}`;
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

/**
 * Why a search found nothing when the start's trains have all run (#401): the server's { lastDay (ISO), country }, the
 * country only if its whole timetable has ended. Of a part of a country it claims less, as trains may still run there.
 */
export function timetableEndText({ lastDay, country }) {
    const date = fullDateName(lastDay);
    // The country first and by itself, as its name would need an article in a sentence ("the Netherlands", "die Türkei")
    return country ? t('status.countryTimetableEnded', { country: regionName(country), date })
        : t('status.stationTimetableEnded', { date });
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
