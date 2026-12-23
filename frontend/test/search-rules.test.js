import test from 'node:test';
import assert from 'node:assert/strict';
import { bestMatch, clickSelectsAll, namesChosenStation, nextMarked } from '../js/search-rules.js';

const KOELN = { id: 'germany:1', name: 'Köln Hbf' };
const DEUTZ = { id: 'germany:2', name: 'Köln Messe/Deutz' };

test('a click into the focused field keeps the example selected, so typing replaces it', () => {
    assert.equal(clickSelectsAll(true, 'Krems Bahnhof', 'Krems Bahnhof'), true);
});

test('a click into a text being typed sets the cursor', () => {
    assert.equal(clickSelectsAll(true, 'Krem', 'Krems Bahnhof'), false);
    assert.equal(clickSelectsAll(true, '', null), false);
});

test('a click that brings the focus leaves the selecting to the focus', () => {
    assert.equal(clickSelectsAll(false, 'Krems Bahnhof', 'Krems Bahnhof'), false);
});

test('a typed or emptied field no longer names the chosen station', () => {
    assert.equal(namesChosenStation('Köln Hbf', 'Köln Hbf'), true);
    assert.equal(namesChosenStation('Köln', 'Köln Hbf'), false);
    assert.equal(namesChosenStation('', 'Köln Hbf'), false);
    assert.equal(namesChosenStation('', null), false);
});

test('a typed text stands for the best match of its search', () => {
    assert.equal(bestMatch([KOELN, DEUTZ], 'Köln', 'Köln'), KOELN);
});

test('a text without a match, with a failed search or changed meanwhile stands for no station', () => {
    assert.equal(bestMatch([], 'Kxln', 'Kxln'), null);
    assert.equal(bestMatch(null, 'Köln', 'Köln'), null);
    assert.equal(bestMatch([KOELN], 'Köln', 'Kölleda'), null);
});

test('the arrow keys walk the results and go around the ends', () => {
    assert.equal(nextMarked(-1, 1, 3), 0);
    assert.equal(nextMarked(-1, -1, 3), 2);
    assert.equal(nextMarked(0, 1, 3), 1);
    assert.equal(nextMarked(2, 1, 3), 0);
    assert.equal(nextMarked(0, -1, 3), 2);
});
