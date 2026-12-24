import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
    LEVELS, TILE_SIZE, boundsOf, elevationTile, flattenWater, heightAt, heightField, heightScale, mercatorX, mercatorY,
    nearestStation, reliefPixels, thinned, withAloneKm,
} from '../js/landscape-field.js';
import { distanceKm } from '../js/region-rules.js';

const station = (name, longitude, latitude, trainsPerDay) => ({ name, longitude, latitude, trainsPerDay });
const VIENNA = station('Vienna', 16.4, 48.2, 400);
const LINZ = station('Linz', 14.3, 48.3, 100);
const GRAZ = station('Graz', 15.4, 47.1, 100);

function heightOver(field, longitude, latitude) {
    return heightAt(field, (mercatorX(longitude) - field.left) / field.cell,
        (mercatorY(latitude) - field.top) / field.cell);
}

function assertClose(actual, expected, tolerance) {
    assert.ok(Math.abs(actual - expected) <= tolerance, `${actual} is not within ${tolerance} of ${expected}`);
}

test('four times the trains are twice the height', () => {
    const heightOf = heightScale([VIENNA, LINZ]);
    assert.equal(heightOf(400), 1);
    assert.equal(heightOf(100), 0.5);
});

test('a peak is as high as its station and the land between stations is flat', () => {
    const field = heightField([VIENNA, LINZ, GRAZ], []);
    assertClose(heightOver(field, VIENNA.longitude, VIENNA.latitude), 1, 0.05);
    assertClose(heightOver(field, LINZ.longitude, LINZ.latitude), 0.5, 0.05);
    assert.equal(heightOver(field, 15.35, 48.25), 0);
});

test('a row of close stops does not pile up into a false peak', () => {
    const row = Array.from({ length: 6 }, (_, i) => station(`Stop ${i}`, 14.3 + i * 0.01, 48.3, 100));
    const field = heightField([VIENNA, ...row], []);
    assert.ok(heightOver(field, 14.325, 48.3) < 0.65);
});

test('a ridge follows the bends of its track, below the peaks at its ends', () => {
    const bend = [15.4, 48.6];
    const track = { trainsPerDay: 400,
        points: [[LINZ.longitude, LINZ.latitude], bend, [VIENNA.longitude, VIENNA.latitude]] };
    const field = heightField([VIENNA, LINZ], [track]);
    assertClose(heightOver(field, ...bend), 0.75, 0.05);
    assert.equal(heightOver(field, 15.35, 48.25), 0);
});

test('overlapping stretches of one line keep its height', () => {
    const stretch = { trainsPerDay: 100, points: [[14.8, 48.3], [15.6, 48.3]] };
    const once = heightField([VIENNA, LINZ], [stretch]);
    const twice = heightField([VIENNA, LINZ], [stretch, stretch]);
    assert.equal(heightOver(twice, 15.2, 48.3), heightOver(once, 15.2, 48.3));
});

test('the field leaves room for the mountains at its edges', () => {
    const [[west, south], [east, north]] = boundsOf(heightField([VIENNA], []));
    assert.ok(west < VIENNA.longitude && east > VIENNA.longitude);
    assert.ok(south < VIENNA.latitude && north > VIENNA.latitude);
    assertClose(distanceKm({ longitude: west, latitude: 48.2 }, VIENNA), 27, 0.5);
});

test('reports the share of the stretches done', () => {
    const stretch = { trainsPerDay: 1, points: [[14.8, 48.3], [14.81, 48.3]] };
    const shares = [];
    heightField([VIENNA], Array(1000).fill(stretch), share => shares.push(share));
    assert.deepEqual(shares, [0, 0.5]);
});

/** Water east of the longitude. */
function waterEastOf(field, longitude) {
    const coast = (mercatorX(longitude) - field.left) / field.cell;
    return Uint8Array.from(field.heights, (_, index) => index % field.width >= coast ? 1 : 0);
}

test('a peak at the coast keeps its height on land and leaves the sea flat', () => {
    const field = heightField([VIENNA], []);
    flattenWater(field, waterEastOf(field, VIENNA.longitude + 0.01), [VIENNA]);
    assertClose(heightOver(field, VIENNA.longitude, VIENNA.latitude), 1, 0.05);
    assert.ok(heightOver(field, VIENNA.longitude - 0.05, VIENNA.latitude) > 0.5);
    assert.equal(heightOver(field, VIENNA.longitude + 0.03, VIENNA.latitude), 0);
    assert.equal(heightOver(field, VIENNA.longitude + 0.1, VIENNA.latitude), 0);
});

test('a station on a pier in the water keeps its peak', () => {
    const field = heightField([VIENNA], []);
    flattenWater(field, new Uint8Array(field.heights.length).fill(1), [VIENNA]);
    assert.ok(Math.max(...field.heights) > 0.9);
    assert.equal(field.heights.filter(height => height > 0).length, 1);
});

test('away from stations the land falls towards the coast', () => {
    const track = { trainsPerDay: 400, points: [[14.8, 48.3], [15.8, 48.3]] };
    const field = heightField([VIENNA, LINZ], [track]);
    const before = heightOver(field, 15.28, 48.3);
    flattenWater(field, waterEastOf(field, 15.3), [VIENNA, LINZ]);
    const nearCoast = heightOver(field, 15.285, 48.3);
    assert.ok(nearCoast > 0 && nearCoast < before);
    assert.equal(heightOver(field, 15.299, 48.3), 0);
    assert.equal(heightOver(field, 15.4, 48.3), 0);
    assertClose(heightOver(field, 15.2, 48.3), before, 0.01);
});

test('a height tile holds the elevation in metres', () => {
    const field = heightField([VIENNA], []);
    const zoom = 9;
    const x = mercatorX(VIENNA.longitude) * 2 ** zoom;
    const y = mercatorY(VIENNA.latitude) * 2 ** zoom;
    const tile = elevationTile(field, zoom, Math.floor(x), Math.floor(y));
    const pixel = 4 * (Math.floor(y % 1 * TILE_SIZE) * TILE_SIZE + Math.floor(x % 1 * TILE_SIZE));
    const metres = tile[pixel] * 256 + tile[pixel + 1] + tile[pixel + 2] / 256 - 32768;
    assertClose(metres, 20000, 700);
    const farAway = elevationTile(field, zoom, 0, 0);
    assert.deepEqual([...farAway.slice(0, 4)], [128, 0, 0, 255]);
});

test('the relief takes the valley colour on flat land and the summit colour on the busiest peak', () => {
    const colours = LEVELS.map((_, index) => [index * 40, 100, 100]);
    const stations = [station('Hub', 16.4, 48.2, 1000)];
    const field = heightField(stations, []);
    const pixels = reliefPixels(field, colours, heightScale(stations));
    const centre = Math.floor(field.height / 2) * field.width + Math.floor(field.width / 2);
    assert.equal(pixels[0], 0);
    assertClose(pixels[4 * centre], 240, 25);
});

test('a station stands alone up to the nearest busier one', () => {
    const [vienna, linz, graz] = withAloneKm([GRAZ, VIENNA, LINZ].sort((a, b) => a.name.localeCompare(b.name)));
    assert.equal(vienna.aloneKm, 999);
    assert.equal([linz, graz].find(({ name }) => name === 'Linz').aloneKm, distanceKm(LINZ, VIENNA));
});

test('finds the station nearest to a place, within a limit', () => {
    const place = { longitude: 14.4, latitude: 48.3 };
    assert.equal(nearestStation([VIENNA, LINZ, GRAZ], place, 20), LINZ);
    assert.equal(nearestStation([VIENNA, LINZ, GRAZ], place, 5), null);
});

test('a thinned line keeps its ends and points far enough apart', () => {
    const line = [[14, 48], [14.001, 48], [14.02, 48], [14.021, 48], [14.022, 48]];
    assert.deepEqual(thinned(line, 1), [[14, 48], [14.02, 48], [14.022, 48]]);
});
