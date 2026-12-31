// How often a station can be reached the way it is shown (#421): the days and departures the search counted over the
// next 4 weeks, in one phrase. DOM-free, so node --test can import it.
import { dayMonthName, t } from './i18n.js';
import { daysLater, FOUR_WEEKS_DAYS, timetableToday } from './running-days.js';

// Trains that run daily pause on a few public holidays
const DAILY_FROM_DAYS = 24;

/**
 * "7 a day" where the trip is possible on nearly every day, else "on 14 of 28 days"; "7 a day, timetable until Dec 31"
 * where a timetable ends before the 4 weeks do, as only its days are counted then. Empty where nothing is counted, and
 * for estimated days (#259), which would only be worked out from the weekdays. station is a found one ({ days,
 * departures, coveredDays, estimatedOnly }), today an ISO date.
 */
export function frequencyText({ days, departures, coveredDays = FOUR_WEEKS_DAYS, estimatedOnly },
    today = timetableToday()) {
    if (days == null || estimatedOnly === true) return '';
    const isDaily = days * FOUR_WEEKS_DAYS >= coveredDays * DAILY_FROM_DAYS;
    const text = isDaily ? t('frequency.perDay', { count: Math.round(departures / days) })
        : t('frequency.onDays', { count: days, total: coveredDays });
    if (coveredDays === FOUR_WEEKS_DAYS) return text;
    return t('frequency.timetableUntil', { often: text, date: dayMonthName(daysLater(today, coveredDays - 1)) });
}
