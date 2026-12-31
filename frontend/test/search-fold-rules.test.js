import assert from 'node:assert/strict';
import { test } from 'node:test';

import { defaultQuery, MODES } from '../js/query.js';
import { formAfter, OPEN_FORM, searchDetails } from '../js/search-fold-rules.js';

function after(...events) {
    return events.reduce(formAfter, OPEN_FORM);
}

test('the form folds once a search has reached stations', () => {
    assert.equal(after('search').folded, false);
    assert.equal(after('search', 'stations').folded, true);
    assert.equal(after('stations').folded, false);
});

test('a form opened again stays open while the same search reaches more', () => {
    assert.equal(after('search', 'stations', 'open', 'stations').folded, false);
});

test('a form the visitor is back at work in does not fold under their hands', () => {
    assert.equal(after('search', 'work', 'stations').folded, false);
});

test('a tap on the folded line is no work in the form that a later search would heed', () => {
    assert.equal(after('search', 'stations', 'work', 'open', 'search', 'stations').folded, true);
});

test('a search that fails or reaches nothing leaves the form open', () => {
    assert.equal(after('search', 'open').folded, false);
    assert.equal(after('search', 'stations', 'open').folded, false);
});

test('a new search opens the form until its own stations arrive', () => {
    assert.equal(after('search', 'stations', 'search').folded, false);
    assert.equal(after('search', 'stations', 'search', 'stations').folded, true);
});

test('the line names the changes, direct ones as such', () => {
    assert.equal(searchDetails({ ...defaultQuery(), maxTransfers: 0 }), 'direct');
    assert.equal(searchDetails({ ...defaultQuery(), maxTransfers: 1 }), '1 change');
    assert.equal(searchDetails({ ...defaultQuery(), maxTransfers: 3 }), '3 changes');
});

test('the line names the journey limit if the search had one', () => {
    assert.equal(searchDetails({ ...defaultQuery(), maxJourneyHours: 8 }), '1 change · 8h');
    assert.equal(searchDetails({ ...defaultQuery(), maxJourneyHours: 2.5 }), '1 change · 2h 30m');
});

test('the network reach ignores the journey limit, so its line names none', () => {
    assert.equal(searchDetails({ ...defaultQuery(), mode: MODES.network, maxJourneyHours: 8 }), '1 change');
});
