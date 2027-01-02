import { test } from 'node:test';
import assert from 'node:assert/strict';
import { stepTo, VIEWS, viewAfter } from '../js/panel-steps.js';

const { list, card, journey } = VIEWS;

/** The history after the panel has shown these views in turn: the entries' views from the map's (null) to the last. */
function entriesAfter(...views) {
    const entries = [null];
    for (const view of views) {
        const step = stepTo(view, entries.at(-1));
        if (step?.go) entries.splice(step.go);
        if (step?.replace) entries.splice(-1, 1, step.replace);
        if (step?.push) entries.push(step.push);
    }
    return entries.map(entry => entry?.view ?? null);
}

test('the list, a card opened from it and its journey are a step each', () => {
    assert.deepEqual(entriesAfter(list, card, journey), [null, list, card, journey]);
    assert.deepEqual(entriesAfter(card, journey), [null, card, journey]);
});

test('the buttons leave no step behind that Back would have to take again', () => {
    assert.deepEqual(entriesAfter(list, card, journey, card, list, null), [null]);
    assert.deepEqual(entriesAfter(list, card, null), [null]);
    assert.deepEqual(entriesAfter(card, null), [null]);
});

test('another station\'s card takes the place of the last one\'s', () => {
    assert.deepEqual(entriesAfter(card, card, card), [null, card]);
});

test('the list opened over a card takes its place, unless the card came from the list', () => {
    assert.deepEqual(entriesAfter(card, list), [null, list]);
    assert.deepEqual(entriesAfter(list, card, list), [null, list]);
});

test('closing a panel without an entry of its own leaves the history alone', () => {
    assert.equal(stepTo(null, null), null);
});

test('Back and Forward show the entry\'s view', () => {
    const entries = {
        list: { view: list, depth: 1 }, card: { view: card, depth: 2 }, journey: { view: journey, depth: 3 }
    };
    assert.equal(viewAfter(entries.journey, entries.card), card);
    assert.equal(viewAfter(entries.card, entries.list), list);
    assert.equal(viewAfter(entries.list, null), null);
    assert.equal(viewAfter(null, entries.card), card);
    // Several steps at once
    assert.equal(viewAfter(entries.journey, null), null);
});

test('Back from a journey shows its card, also at an entry that the pages\' tabs have added', () => {
    assert.equal(viewAfter({ view: journey, depth: 1 }, null), card);
});
