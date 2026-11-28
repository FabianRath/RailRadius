import { test } from 'node:test';
import assert from 'node:assert/strict';
import { folderSummary, groupOverrides } from '../js/station-sanity-rules.js';

const override = (stopId, action, group) => ({ stopId, action, group });

test('overrides fold by their group in the order the file first names it, ungrouped ones apart', () => {
    const { loose, folders } = groupOverrides([
        override('a:1', 'move', null),
        override('b:1', 'hide', 'Bus stops'),
        override('c:1', 'checked', 'Checked'),
        override('b:2', 'hide', 'Bus stops'),
    ]);

    assert.deepEqual(loose.map(o => o.stopId), ['a:1']);
    assert.deepEqual(folders.map(f => [f.name, f.overrides.map(o => o.stopId)]),
        [['Bus stops', ['b:1', 'b:2']], ['Checked', ['c:1']]]);
});

test('a folder sums up its stops by action, the most frequent first', () => {
    const folder = { name: 'Bus stops',
        overrides: [override('b:1', 'checked'), override('b:2', 'hide'), override('b:3', 'hide')] };

    assert.equal(folderSummary(folder), '3 stops: 2 hide, 1 checked');
    assert.equal(folderSummary({ name: 'One', overrides: [override('b:1', 'hide')] }), '1 stop: 1 hide');
});
