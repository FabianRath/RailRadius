import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
    loadUntimedStationNames, localStationName, setStationNames, stationName, untimedStationNamesSettled
} from '../js/station-names.js';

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

// The order of these two matters: the module loads those names once
test('a failed load of the names of stations without timetable is made again at the next call', async t => {
    const warnings = t.mock.method(console, 'warn', () => {});

    await loadUntimedStationNames(() => Promise.reject(new Error('HTTP 500')));
    assert.equal(stationName('osm:2', 'Мост'), 'Мост');
    assert.equal(warnings.mock.callCount(), 1);
});

test('the names of stations without timetable are loaded once and stay beside the others', async () => {
    let asked = 0;
    let answer;
    const fetchNames = () => {
        asked++;
        return new Promise(resolve => { answer = resolve; });
    };
    setStationNames({ 'at:1': 'Vienna Meidling' });
    loadUntimedStationNames(fetchNames);
    const again = loadUntimedStationNames(fetchNames);
    // Names that come while the second answer is on its way stay
    setStationNames({ 'at:1': 'Wien Meidling' });
    answer({ 'osm:2': 'Most' });
    await again;
    await untimedStationNamesSettled();
    await loadUntimedStationNames(fetchNames);

    assert.equal(asked, 1);
    assert.equal(stationName('osm:2', 'Мост'), 'Most');
    assert.equal(stationName('at:1', 'Wien-Meidling'), 'Wien Meidling');
});

test('names given again replace the earlier ones', () => {
    setStationNames({ 'at:1': 'Vienna Meidling' });
    setStationNames({});

    assert.equal(stationName('at:1', 'Wien Meidling'), 'Wien Meidling');
});
