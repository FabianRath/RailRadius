import { afterEach, test } from 'node:test';
import assert from 'node:assert/strict';
import {
    hasEstimatedDays, runningDaysText, showsTrainDays, timetableEndText, timetableToday, trainDaysText
} from '../js/running-days.js';
import { FALLBACK_LANGUAGE, setLanguage } from '../js/i18n.js';

afterEach(() => setLanguage(FALLBACK_LANGUAGE));

const NEXT_DATES = ['2026-12-04', '2026-12-11'];
const DAY_MS = 24 * 60 * 60 * 1000;
const TODAY = '2026-12-24';
const DAILY = [1, 2, 3, 4, 5, 6, 7];

function days(weekdays, dayCount, dates = NEXT_DATES, lastDate = '2027-03-14') {
    return { weekdays, dayCount, dates, lastDate };
}

/** The server's summary of a journey on the weekdays from first to last, except on the dates of without. */
function runs(weekdays, { first = TODAY, last = '2027-01-20', without = [], also = [] } = {}) {
    const dates = [];
    for (let ms = Date.parse(first); ms <= Date.parse(last); ms += DAY_MS) {
        const date = new Date(ms).toISOString().slice(0, 10);
        const onPattern = weekdays.includes(new Date(ms).getUTCDay() || 7) && !without.includes(date);
        if (onPattern || also.includes(date)) dates.push(date);
    }
    return { weekdays, dayCount: dates.length, dates: dates.slice(0, 5), lastDate: dates.at(-1) };
}

function textOf(runningDays) {
    return runningDaysText(runningDays, false, '4w', TODAY);
}

test('an ended timetable is told with its last day, of a whole country by its name', () => {
    assert.equal(timetableEndText({ lastDay: '2026-12-31', country: 'GR' }),
        'Greece: the timetable ended on December 31, 2026. We have no newer one yet.');
    assert.match(timetableEndText({ lastDay: '2026-12-31', country: null }),
        /^Our timetable has no trains from this station after December 31, 2026\./);
    setLanguage('de');
    assert.equal(timetableEndText({ lastDay: '2026-12-31', country: 'TR' }),
        'Türkei: Der Fahrplan endete am 31. Dezember 2026. Einen neueren haben wir noch nicht.');
    assert.match(timetableEndText({ lastDay: '2026-12-31', country: null }), /nach dem 31\. Dezember 2026\./);
});

test('three or more consecutive weekdays become a range', () => {
    assert.equal(textOf(runs([1, 2, 3, 4, 5])), 'Departs Mon–Fri · within the next 4 weeks');
});

test('shorter runs of weekdays are listed', () => {
    assert.equal(textOf(runs([6, 7])), 'Departs Sat, Sun · within the next 4 weeks');
    assert.equal(textOf(runs([1, 2, 3, 5])), 'Departs Mon–Wed, Fri · within the next 4 weeks');
});

test('every weekday is daily', () => {
    assert.equal(textOf(runs(DAILY)), 'Departs daily · within the next 4 weeks');
});

test('a day of the pattern without the journey is named', () => {
    assert.equal(textOf(runs(DAILY, { without: ['2026-12-25'] })),
        'Departs daily, except Fri, Dec 25 · within the next 4 weeks');
    assert.equal(textOf(runs([1, 2, 3, 4, 5], { without: ['2026-12-25', '2026-12-28'] })),
        'Departs Mon–Fri, except Fri, Dec 25 · Mon, Dec 28 · within the next 4 weeks');
});

test('exceptions after the dates the server names are counted', () => {
    assert.equal(textOf(runs(DAILY, { without: ['2026-12-25', '2027-01-01'] })),
        'Departs daily, except Fri, Dec 25 and 1 more day · within the next 4 weeks');
    assert.equal(textOf(runs(DAILY, { without: ['2027-01-01', '2027-01-06'] })),
        'Departs daily, except on 2 days · within the next 4 weeks');
});

test('a day off the pattern among the named dates hides no exception', () => {
    assert.equal(textOf(runs([1, 2, 3, 4, 5], { without: ['2027-01-01'], also: ['2026-12-26'] })),
        'Departs Mon–Fri, except on 1 day · within the next 4 weeks');
});

test('a pattern that starts later or ends earlier than the days searched says so', () => {
    assert.equal(textOf(runs([1, 2, 3, 4, 5], { first: '2026-12-28' })),
        'Departs Mon–Fri from Mon, Dec 28 · within the next 4 weeks');
    assert.equal(textOf(runs(DAILY, { last: '2027-01-09', without: ['2026-12-25'] })),
        'Departs daily until Sat, Jan 9, except Fri, Dec 25 · within the next 4 weeks');
});

test('a pattern whose next day is not today needs no start', () => {
    assert.equal(textOf(runs([6, 7], { first: '2026-12-26' })), 'Departs Sat, Sun · within the next 4 weeks');
});

test('a train leaving a day after or before its service day has no start or end of its own', () => {
    // At 24:24, or in the evening in New York, the server's 4 weeks of service days are a day later or earlier
    assert.equal(textOf(runs(DAILY, { first: '2026-12-25', last: '2027-01-21' })),
        'Departs daily · within the next 4 weeks');
    assert.equal(textOf(runs(DAILY, { first: '2026-12-23', last: '2027-01-19' })),
        'Departs daily · within the next 4 weeks');
    assert.equal(textOf(runs(DAILY, { first: '2026-12-26', last: '2027-01-21' })),
        'Departs daily from Sat, Dec 26 · within the next 4 weeks');
});

test('the exceptions are worded in the interface language', () => {
    setLanguage('de');
    assert.equal(textOf(runs(DAILY, { first: '2026-12-26', without: ['2026-12-27', '2027-01-01', '2027-01-06'] })),
        'Abfahrt täglich ab Sa., 26. Dez., außer am So., 27. Dez. und an 2 weiteren Tagen'
        + ' · in den nächsten 4 Wochen');
    assert.equal(textOf(runs(DAILY, { last: '2027-01-09', without: ['2027-01-01'] })),
        'Abfahrt täglich bis Sa., 9. Jan., außer an 1 Tag · in den nächsten 4 Wochen');
});

test('no weekday pattern lists the next dates', () => {
    assert.equal(runningDaysText(days([], 2)), 'Departs only Fri, Dec 4 · Fri, Dec 11 · within the next 4 weeks');
});

test('dates beyond the listed ones are counted', () => {
    assert.equal(runningDaysText(days([], 3)), 'Departs only Fri, Dec 4 · Fri, Dec 11 and 1 more day · within the next 4 weeks');
    assert.equal(runningDaysText(days([], 9)), 'Departs only Fri, Dec 4 · Fri, Dec 11 and 7 more days · within the next 4 weeks');
});

test('estimated days give the weekdays as usual, never dates', () => {
    assert.equal(runningDaysText(days([1, 3, 5], 12), true), 'Usually departs Mon, Wed, Fri (no dates published)');
    assert.equal(trainDaysText(days([1, 2, 3, 4, 5], 20), true), 'Usually Mon–Fri (no dates published)');
    assert.equal(trainDaysText(days([1, 2, 3, 4, 5, 6, 7], 27), true), 'Usually daily (no dates published)');
});

test('over the whole timetable the days need no horizon (#274)', () => {
    const wholeTimetable = options => runningDaysText(runs([1, 2, 3, 4, 5], options), false, 'all', TODAY);
    assert.equal(wholeTimetable({ last: '2030-12-31' }), 'Departs Mon–Fri');
    assert.equal(wholeTimetable({ last: '2030-12-31', without: ['2027-03-26'] }), 'Departs Mon–Fri, except on 1 day');
});

test('over the whole timetable a pattern that ends within a year says when', () => {
    assert.equal(runningDaysText(runs(DAILY, { last: '2027-01-09' }), false, 'all', TODAY),
        'Departs daily until Sat, Jan 9');
});

test('estimated days without a weekday pattern still list the dates', () => {
    assert.equal(runningDaysText(days([], 2), true), 'Departs only Fri, Dec 4 · Fri, Dec 11 · within the next 4 weeks');
});

test('estimated days are worded in the interface language', () => {
    setLanguage('de');
    assert.equal(trainDaysText(days([1, 3, 5], 12), true), 'Meist Mo, Mi, Fr (genaue Tage nicht veröffentlicht)');
});

test('the days are named in the interface language', () => {
    setLanguage('de');
    assert.equal(textOf(runs([1, 2, 3, 4, 5])), 'Abfahrt Mo–Fr · in den nächsten 4 Wochen');
    assert.equal(runningDaysText(days([], 4)), 'Abfahrt nur Fr., 4. Dez. · Fr., 11. Dez. und 2 weitere Tage · in den nächsten 4 Wochen');
});

test('a train with a weekday pattern shows its first and last day', () => {
    assert.equal(trainDaysText(runs([6, 7], { first: '2026-12-26', last: '2027-03-14' })), 'Sat, Sun · Dec 26 – Mar 14');
    assert.equal(trainDaysText(runs(DAILY)), 'Daily · Dec 24 – Jan 20');
    setLanguage('de');
    assert.equal(trainDaysText(runs([1, 4, 5], { last: '2027-01-08' })), 'Mo, Do, Fr · 24. Dez. – 8. Jan.');
});

test('a train names the days of its pattern on which it does not run', () => {
    assert.equal(trainDaysText(runs(DAILY, { without: ['2026-12-25', '2027-01-01'] })),
        'Daily · Dec 24 – Jan 20, except Fri, Dec 25 and 1 more day');
});

test('today is the date on the timetables\' clock, written as ISO', context => {
    context.mock.timers.enable({ apis: ['Date'], now: Date.parse('2026-12-31T23:30:00Z') });

    assert.equal(timetableToday(), '2027-01-01');
});

test('a train listed by its dates needs no range', () => {
    assert.equal(trainDaysText(days([], 3)), 'Only Fri, Dec 4 · Fri, Dec 11 and 1 more day');
});

test('only an irregular journey or one without a common day lists the days of each train', () => {
    assert.equal(showsTrainDays({ hasCommonDay: true, runningDays: days([1, 2, 3, 4, 5], 20) }), false);
    assert.equal(showsTrainDays({ hasCommonDay: true, runningDays: null }), false);
    assert.equal(showsTrainDays({ hasCommonDay: true, runningDays: days([], 3) }), true);
    assert.equal(showsTrainDays({ hasCommonDay: false, runningDays: null }), true);
});

test('a journey with an estimated train lists each train\'s days', () => {
    const station = { hasCommonDay: true, runningDays: days([1, 3, 5], 12),
        legs: [{ type: 'TRAIN' }, { type: 'TRANSFER' }, { type: 'TRAIN', daysEstimated: true }] };

    assert.equal(hasEstimatedDays(station), true);
    assert.equal(showsTrainDays(station), true);
    assert.equal(showsTrainDays({ ...station, legs: [{ type: 'TRAIN' }] }), false);
});
