import { afterEach, test } from 'node:test';
import assert from 'node:assert/strict';
import {
    hasEstimatedDays, runningDaysText, showsTrainDays, trainDaysText
} from '../js/running-days.js';
import { FALLBACK_LANGUAGE, setLanguage } from '../js/i18n.js';

afterEach(() => setLanguage(FALLBACK_LANGUAGE));

const NEXT_DATES = ['2026-12-04', '2026-12-11'];

function days(weekdays, dayCount, dates = NEXT_DATES, lastDate = '2027-03-14') {
    return { weekdays, dayCount, dates, lastDate };
}

test('three or more consecutive weekdays become a range', () => {
    assert.equal(runningDaysText(days([1, 2, 3, 4, 5], 20)), 'Departs Mon–Fri · within the next 4 weeks');
});

test('shorter runs of weekdays are listed', () => {
    assert.equal(runningDaysText(days([6, 7], 8)), 'Departs Sat, Sun · within the next 4 weeks');
    assert.equal(runningDaysText(days([1, 2, 3, 5], 16)), 'Departs Mon–Wed, Fri · within the next 4 weeks');
});

test('every weekday is daily', () => {
    assert.equal(runningDaysText(days([1, 2, 3, 4, 5, 6, 7], 27)), 'Departs daily · within the next 4 weeks');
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
    assert.equal(runningDaysText(days([1, 2, 3, 4, 5], 200), false, 'all'), 'Departs Mon–Fri');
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
    assert.equal(runningDaysText(days([1, 2, 3, 4, 5], 20)), 'Abfahrt Mo–Fr · in den nächsten 4 Wochen');
    assert.equal(runningDaysText(days([], 4)), 'Abfahrt nur Fr., 4. Dez. · Fr., 11. Dez. und 2 weitere Tage · in den nächsten 4 Wochen');
});

test('a train with a weekday pattern shows its first and last day', () => {
    assert.equal(trainDaysText(days([6, 7], 30)), 'Sat, Sun · Dec 4 – Mar 14');
    assert.equal(trainDaysText(days([1, 2, 3, 4, 5, 6, 7], 30)), 'Daily · Dec 4 – Mar 14');
    setLanguage('de');
    assert.equal(trainDaysText(days([1, 4, 5], 6, NEXT_DATES, '2026-12-11')),
        'Mo, Do, Fr · 4. Dez. – 11. Dez.');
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
