import { test } from 'node:test';
import assert from 'node:assert/strict';
import { boundsOfStations, fitTransform, screenPoint } from '../js/network-graph-rules.js';

test('bounds ignore stations without finite coordinates', () => {
    assert.deepEqual(boundsOfStations([
        { latitude: 48, longitude: 16 },
        { latitude: 50, longitude: 18 },
        { latitude: null, longitude: 17 },
        { latitude: 49, longitude: Infinity },
    ]), {
        minLatitude: 48,
        maxLatitude: 50,
        minLongitude: 16,
        maxLongitude: 18,
    });
    assert.equal(boundsOfStations([{ latitude: null, longitude: 1 }]), null);
});

test('fit transform places opposite network bounds inside the padded canvas', () => {
    const bounds = { minLatitude: 48, maxLatitude: 50, minLongitude: 16, maxLongitude: 18 };
    const transform = fitTransform(bounds, 800, 500, 20);
    const points = [
        screenPoint({ latitude: 48, longitude: 16 }, transform),
        screenPoint({ latitude: 50, longitude: 18 }, transform),
    ];

    assert.ok(points.every(point => point.x >= 20 && point.x <= 780));
    assert.ok(points.every(point => point.y >= 20 && point.y <= 480));
});
