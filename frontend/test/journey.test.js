import { test } from 'node:test';
import assert from 'node:assert/strict';
import { journeyRoute } from '../js/journey.js';

const COORDINATES = { A: [16.0, 48.0], B: [16.1, 48.0], C: [16.2, 48.0], D: [16.3, 48.0], X: null };
const coordinatesOf = stopId => COORDINATES[stopId];

function train(fromStopId, toStopId, track) {
    return { type: 'TRAIN', fromStopId, toStopId, track };
}

test('a train that passes its alighting station earlier is drawn to where the rider leaves it', () => {
    const path = ['A', 'B', 'C', 'B', 'D'];
    const legs = [{ ...train('A', 'B'), toPathIndex: 3 }, { ...train('B', 'D'), toPathIndex: 4 }];

    const route = journeyRoute({ path, legs }, coordinatesOf);

    assert.deepEqual(route.lines.map(line => line.coordinates.length), [4, 2]);
});

test('without a track a train is one solid line through its stops', () => {
    const route = journeyRoute({ path: ['A', 'B', 'C'], legs: [train('A', 'C')] }, coordinatesOf);

    assert.deepEqual(route.lines, [{ coordinates: [[16.0, 48.0], [16.1, 48.0], [16.2, 48.0]], level: 0,
        unmatched: false, dashed: false }]);
});

test('stop pairs along the tracks join into one line', () => {
    const track = [[[16.0, 48.0], [16.05, 48.1], [16.1, 48.0]], [[16.1, 48.0], [16.15, 48.1], [16.2, 48.0]]];
    const route = journeyRoute({ path: ['A', 'B', 'C'], legs: [train('A', 'C', track)] }, coordinatesOf);

    assert.deepEqual(route.lines, [{ coordinates: [[16.0, 48.0], [16.05, 48.1], [16.1, 48.0], [16.15, 48.1],
        [16.2, 48.0]], level: 0, unmatched: false, dashed: false }]);
});

test('a stop pair off the tracks is a straight line of its own, marked unmatched', () => {
    const track = [[[16.0, 48.0], [16.05, 48.1], [16.1, 48.0]], null, null];
    const route = journeyRoute({ path: ['A', 'B', 'C', 'D'], legs: [train('A', 'D', track)] }, coordinatesOf);

    assert.deepEqual(route.lines.map(line => [line.unmatched, line.coordinates.length]), [[false, 3], [true, 3]]);
    assert.deepEqual(route.lines[1].coordinates, [[16.1, 48.0], [16.2, 48.0], [16.3, 48.0]]);
});

test('each train gets the level of its index, and a stop without coordinates draws no line', () => {
    const legs = [train('A', 'B', [null]), { type: 'TRANSFER', fromStopId: 'B', toStopId: 'B' }, train('B', 'X', [null])];
    const route = journeyRoute({ path: ['A', 'B', 'X'], legs }, coordinatesOf);

    assert.deepEqual(route.lines, [{ coordinates: [[16.0, 48.0], [16.1, 48.0]], level: 0, unmatched: true,
        dashed: false }]);
    assert.deepEqual(route.stopIds, ['A', 'B', 'X']);
});

test('a train with estimated days has its lines marked dashed', () => {
    const track = [[[16.0, 48.0], [16.05, 48.1], [16.1, 48.0]], null];
    const legs = [{ ...train('A', 'C', track), daysEstimated: true }];
    const route = journeyRoute({ path: ['A', 'B', 'C'], legs }, coordinatesOf);

    assert.deepEqual(route.lines.map(line => line.dashed), [true, true]);
});

test('only the line without timetable is dashed on a network reach journey', () => {
    const legs = [train('A', 'B'), { ...train('B', 'C'), untimed: true }];
    const route = journeyRoute({ path: ['A', 'B', 'C'], legs }, coordinatesOf);

    assert.deepEqual(route.lines.map(line => line.dashed), [false, true]);
});

test('a train that passes a station twice takes the second visit for the next train', () => {
    const route = journeyRoute({ path: ['A', 'B', 'C', 'B', 'D'], legs: [train('A', 'C'), train('B', 'D')] },
        coordinatesOf);

    assert.deepEqual(route.lines.map(line => line.coordinates), [
        [[16.0, 48.0], [16.1, 48.0], [16.2, 48.0]],
        [[16.1, 48.0], [16.3, 48.0]]
    ]);
});
