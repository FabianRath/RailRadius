import { test } from 'node:test';
import assert from 'node:assert/strict';
import { stationsOfEvent } from '../js/stream-rules.js';

const alpha = { id: 'x:1', name: 'Alpha', country: 'AT', latitude: 48, longitude: 16, importance: 3 };
const beta = { id: 'x:2', name: 'Beta', country: 'HU', latitude: 47, longitude: 19, importance: 1 };
const labels = new Map([alpha, beta].map(station => [station.id, station]));

test('a found station gets its name, country and place from the labels', () => {
    assert.deepEqual(stationsOfEvent({ transfers: 2, ids: ['x:2', 'x:1'], minutes: [65, 130], estimated: [1] }, labels), [
        { stopId: 'x:2', stopName: 'Beta', country: 'HU', latitude: 47, longitude: 19, transfers: 2,
            totalDurationMinutes: 65 },
        { stopId: 'x:1', stopName: 'Alpha', country: 'AT', latitude: 48, longitude: 16, transfers: 2,
            totalDurationMinutes: 130, estimatedOnly: true }
    ]);
});

test('a found station gets how often it is reached, and out of how many days if a timetable ends', () => {
    const event = { transfers: 0, ids: ['x:1', 'x:2'], minutes: [10, 20], days: [28, 5], departures: [90, 9] };

    const [, second] = stationsOfEvent(event, labels);
    assert.deepEqual([second.days, second.departures], [5, 9]);
    assert.ok(!('coveredDays' in second));
    assert.equal(stationsOfEvent({ ...event, coveredDays: [28, 6] }, labels)[1].coveredDays, 6);
});

test('the network reach has no minutes and marks stations on lines without timetable', () => {
    const [found] = stationsOfEvent({ transfers: 0, ids: ['x:1'], untimed: [0] }, labels);

    assert.equal(found.totalDurationMinutes, undefined);
    assert.equal(found.untimed, true);
});

test('stations without a label come whole', () => {
    const other = { stopId: 'osm:2', stopName: 'Halt', transfers: 1, untimed: true };

    assert.deepEqual(stationsOfEvent({ transfers: 1, others: [other] }, labels), [other]);
    assert.deepEqual(stationsOfEvent({ transfers: 1, others: [other] }), [other]);
});

test('a station of data newer than the labels is left out', () => {
    const found = { transfers: 0, ids: ['x:1', 'x:3'], minutes: [10, 20], estimated: [1] };

    assert.deepEqual(stationsOfEvent(found, labels).map(({ stopId }) => stopId), ['x:1']);
});
