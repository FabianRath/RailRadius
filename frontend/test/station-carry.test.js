import assert from 'node:assert/strict';
import { test } from 'node:test';

import { createCarry } from '../js/station-carry.js';

test('a page opens as it was left while the visitor has chosen no station', () => {
    assert.equal(createCarry().arriving('graph'), null);
});

test('the station chosen on one page comes along to the others, once', () => {
    const carry = createCarry();
    carry.chose('search', 'a');

    assert.equal(carry.arriving('search'), null);
    assert.equal(carry.arriving('graph'), 'a');
    assert.equal(carry.arriving('graph'), null);
});

test('a page takes a station again only when another came along since', () => {
    const carry = createCarry();
    carry.chose('search', 'a');
    carry.arriving('graph');
    carry.chose('graph', 'b');

    assert.equal(carry.arriving('search'), 'b');
    assert.equal(carry.arriving('graph'), null);
    carry.chose('search', 'a');
    assert.equal(carry.arriving('graph'), 'a');
});
