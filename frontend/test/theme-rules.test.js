import { test } from 'node:test';
import assert from 'node:assert/strict';
import { otherTheme, resolveTheme } from '../js/theme-rules.js';

test('without a stored choice the map starts light', () => {
    assert.equal(resolveTheme(null), 'light');
});

test('a stored choice is kept', () => {
    assert.equal(resolveTheme('light'), 'light');
    assert.equal(resolveTheme('dark'), 'dark');
});

test('an unknown stored value falls back to light', () => {
    assert.equal(resolveTheme('sepia'), 'light');
});

test('the toggle flips between the two themes', () => {
    assert.equal(otherTheme('light'), 'dark');
    assert.equal(otherTheme('dark'), 'light');
});
