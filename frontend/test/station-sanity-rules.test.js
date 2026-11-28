import { test } from 'node:test';
import assert from 'node:assert/strict';
import { folderSummary, groupByFolder } from '../js/station-sanity-rules.js';

const override = (stopId, action, group) => ({ stopId, action, group });

test('items fold by their group in the order they first name it, ungrouped ones apart', () => {
    const { loose, folders } = groupByFolder([
        override('a:1', 'move', null),
        override('b:1', 'hide', 'Bus stops'),
        override('c:1', 'checked', 'Checked'),
        override('b:2', 'hide', 'Bus stops'),
    ]);

    assert.deepEqual(loose.map(o => o.stopId), ['a:1']);
    assert.deepEqual(folders.map(f => [f.name, f.items.map(o => o.stopId)]),
        [['Bus stops', ['b:1', 'b:2']], ['Checked', ['c:1']]]);
});

test('a folder sums up its stops by the given key, the most frequent first', () => {
    const folder = { name: 'Bus stops',
        items: [override('b:1', 'checked'), override('b:2', 'hide'), override('b:3', 'hide')] };

    assert.equal(folderSummary(folder, o => o.action), '3 stops: 2 hide, 1 checked');
    assert.equal(folderSummary({ name: 'One', items: [override('b:1', 'hide')] }, o => o.action), '1 stop: 1 hide');
});
