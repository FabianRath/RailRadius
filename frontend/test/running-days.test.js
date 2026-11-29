import { afterEach, test } from 'node:test';
import assert from 'node:assert/strict';
import { runningDaysText } from '../js/running-days.js';
import { FALLBACK_LANGUAGE, setLanguage } from '../js/i18n.js';

afterEach(() => setLanguage(FALLBACK_LANGUAGE));

test('three or more consecutive weekdays become a range', () => {
    assert.equal(runningDaysText({ weekdays: [1, 2, 3, 4, 5], dayCount: 20 }), 'Runs Mon–Fri');
});

test('shorter runs of weekdays are listed', () => {
    assert.equal(runningDaysText({ weekdays: [6, 7], dayCount: 8 }), 'Runs Sat, Sun');
    assert.equal(runningDaysText({ weekdays: [1, 2, 3, 5], dayCount: 16 }), 'Runs Mon–Wed, Fri');
});

test('every weekday is daily', () => {
    assert.equal(runningDaysText({ weekdays: [1, 2, 3, 4, 5, 6, 7], dayCount: 27 }), 'Runs daily');
});

test('no weekday pattern counts the days', () => {
    assert.equal(runningDaysText({ weekdays: [], dayCount: 1 }), 'Irregular: 1 day in the timetable');
    assert.equal(runningDaysText({ weekdays: [], dayCount: 4 }), 'Irregular: 4 days in the timetable');
});

test('the days are named in the interface language', () => {
    setLanguage('de');
    assert.equal(runningDaysText({ weekdays: [1, 2, 3, 4, 5], dayCount: 20 }), 'Fährt Mo–Fr');
    assert.equal(runningDaysText({ weekdays: [], dayCount: 2 }), 'Unregelmäßig: 2 Tage im Fahrplan');
});
