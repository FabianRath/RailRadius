import { test } from 'node:test';
import assert from 'node:assert/strict';
import { frequencyText } from '../js/frequency.js';
import { setLanguage } from '../js/i18n.js';

const TODAY = '2026-12-31';

test('a trip possible on nearly every day says how many departures a day it has', () => {
    assert.equal(frequencyText({ days: 28, departures: 196 }), '7 a day');
    assert.equal(frequencyText({ days: 24, departures: 30 }), 'once a day');
});

test('a trip possible on fewer days says on how many', () => {
    assert.equal(frequencyText({ days: 23, departures: 161 }), 'on 23 of 28 days');
    assert.equal(frequencyText({ days: 1, departures: 1 }), 'on 1 of 28 days');
});

test('a daily train of a timetable that ends soon does not look rare', () => {
    assert.equal(frequencyText({ days: 1, departures: 5, coveredDays: 1 }, TODAY), '5 a day, timetable until Dec 31');
    assert.equal(frequencyText({ days: 20, departures: 20, coveredDays: 23 }, TODAY),
        'once a day, timetable until Jan 22');
    assert.equal(frequencyText({ days: 3, departures: 3, coveredDays: 23 }, TODAY),
        'on 3 of 23 days, timetable until Jan 22');
});

test('nothing is said about days that are not counted or only estimated', () => {
    assert.equal(frequencyText({}), '');
    assert.equal(frequencyText({ days: 3, departures: 3, estimatedOnly: true }), '');
});

test('the phrases are translated', () => {
    setLanguage('de');
    assert.equal(frequencyText({ days: 28, departures: 196 }), '7-mal täglich');
    assert.equal(frequencyText({ days: 28, departures: 28 }), 'einmal täglich');
    assert.equal(frequencyText({ days: 14, departures: 20 }), 'an 14 von 28 Tagen');
    assert.equal(frequencyText({ days: 1, departures: 5, coveredDays: 1 }, TODAY),
        '5-mal täglich, Fahrplan bis 31. Dez.');
    setLanguage('en');
});
