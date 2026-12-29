import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
    changesText, countryBadgeHtml, escapeHtml, fmtBytes, fmtChanges, fmtGtfsClock, fmtMins, fmtSeconds, hexToRgb,
    lerpColor, transferLevel, untimedBadgeHtml
} from '../js/util.js';

test('every character that could open markup or leave an attribute is escaped', () => {
    assert.equal(escapeHtml(`<a href="x" title='y'>&amp;</a>`),
        '&lt;a href=&quot;x&quot; title=&#39;y&#39;&gt;&amp;amp;&lt;/a&gt;');
    assert.equal(escapeHtml(null), '');
    assert.equal(escapeHtml(undefined), '');
    assert.equal(escapeHtml(0), '0');
});

test('a country badge escapes its code and is left out without one', () => {
    assert.equal(countryBadgeHtml('AT'), ' <span class="country-badge">AT</span>');
    assert.equal(countryBadgeHtml('<b>'), ' <span class="country-badge">&lt;b&gt;</span>');
    assert.equal(countryBadgeHtml(null), '');
    assert.equal(countryBadgeHtml(''), '');
});

test('journeys with more changes than there are colours count as the last level', () => {
    assert.equal(transferLevel(0), 0);
    assert.equal(transferLevel(5), 5);
    assert.equal(transferLevel(10), 5);
});

test('the untimed badge is shown only for a line without timetable (#297)', () => {
    const badge = untimedBadgeHtml(true);
    assert.match(badge, /^<span class="untimed-badge" title="[^"<>]+">[^<>]+<\/span>$/);
    assert.equal(untimedBadgeHtml(false), '');
    assert.equal(untimedBadgeHtml(undefined), '');
});

test('a time past midnight is shown on the clock of its day (#186)', () => {
    assert.equal(fmtGtfsClock('25:05:00'), '01:05');
    assert.equal(fmtGtfsClock('08:07:59'), '08:07');
    assert.equal(fmtGtfsClock('48:00:00'), '00:00');
});

test('durations are named in hours and minutes', () => {
    assert.equal(fmtMins(45), '45m');
    assert.equal(fmtMins(60), '1h');
    assert.equal(fmtMins(90), '1h 30m');
    assert.equal(fmtSeconds(59), '59s');
    assert.equal(fmtSeconds(60), '1m');
});

test('changes are direct, counted, or unnamed when unknown', () => {
    assert.equal(changesText(null), '');
    assert.equal(changesText(undefined), '');
    assert.equal(changesText(0), 'direct');
    assert.equal(changesText(2), '2 changes');
    assert.equal(fmtChanges(0), '0 changes');
});

test('file sizes turn to GB from 1024 MB on', () => {
    assert.equal(fmtBytes(1023.5 * 1024 * 1024), '1023.5 MB');
    assert.equal(fmtBytes(1024 * 1024 * 1024), '1.00 GB');
    assert.equal(fmtBytes(0), '0.0 MB');
});

test('colours are read and mixed channel by channel', () => {
    assert.deepEqual(hexToRgb('#0a80ff'), [10, 128, 255]);
    assert.equal(lerpColor('#000000', '#ff8000', 0), 'rgb(0,0,0)');
    assert.equal(lerpColor('#000000', '#ff8000', 0.5), 'rgb(128,64,0)');
    assert.equal(lerpColor('#000000', '#ff8000', 1), 'rgb(255,128,0)');
});
