import { test } from 'node:test';
import assert from 'node:assert/strict';
import { localStationName, setStationNames, stationName } from '../js/station-names.js';

test('a station the server names otherwise shows that name, with its own name as the local one', () => {
    setStationNames({ 'at:1': 'Vienna Meidling', 'rs:7': 'Beograd centar' });

    assert.equal(stationName('at:1', 'Wien Meidling'), 'Vienna Meidling');
    assert.equal(localStationName('at:1', 'Wien Meidling'), 'Wien Meidling');
    assert.equal(stationName('rs:7', 'Београд центар'), 'Beograd centar');
});

test('a station the server does not list keeps its name and has no second one', () => {
    setStationNames({ 'at:1': 'Vienna Meidling' });

    assert.equal(stationName('at:2', 'Krems an der Donau'), 'Krems an der Donau');
    assert.equal(localStationName('at:2', 'Krems an der Donau'), null);
});

test('names given again replace the earlier ones', () => {
    setStationNames({ 'at:1': 'Vienna Meidling' });
    setStationNames({});

    assert.equal(stationName('at:1', 'Wien Meidling'), 'Wien Meidling');
});
