// Checks scripts/graph-layout.mjs (#488) without a server: its layout is a metro map (#490), the same every run, that
// also places stations without coordinates, and the lines it writes are the recorded ones that the server's
// NetworkLayoutsTest reads.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';
import { encodeLayout } from '../graph-layout.mjs';
import { layOutNetwork } from '../lib/network-layout.mjs';
import { railLinks } from '../lib/rail-links.mjs';

const root = new URL('../../', import.meta.url);
const LINK_LENGTH = 30;
const PART_GAP = 300;

const at = (latitude, longitude) => ({ latitude, longitude });
/** The links of a line over `count` stations from number `first` on. */
const line = (count, first = 0) => Array.from({ length: count - 1 }, (_, i) => [first + i, first + i + 1]).flat();
const lengthOf = ({ x, y }, from, to) => Math.hypot(x[to] - x[from], y[to] - y[from]);

/** How far each link is turned from the nearest multiple of 45 degrees. */
function degreesOff({ x, y }, links) {
    return Array.from({ length: links.length / 2 }, (_, link) => {
        const [from, to] = [links[2 * link], links[2 * link + 1]];
        const degrees = Math.atan2(y[to] - y[from], x[to] - x[from]) * 180 / Math.PI;
        return Math.abs(degrees - 45 * Math.round(degrees / 45));
    });
}

// Sixteen towns in rows and columns, not quite in line, each linked to the next ones over three stations of its own
function townGrid() {
    const places = Array.from({ length: 16 }, (_, town) =>
        at(50 - Math.floor(town / 4) + 0.2 * Math.sin(town), town % 4 * 1.5 + 0.2 * Math.cos(3 * town)));
    const links = [];
    for (let town = 0; town < 16; town++) {
        for (const next of [town % 4 < 3 ? town + 1 : -1, town + 4]) {
            if (next < 0 || next >= 16) continue;
            const between = [1, 2, 3].map(step => {
                const part = step / 4;
                return places.push(at(places[town].latitude * (1 - part) + places[next].latitude * part,
                    places[town].longitude * (1 - part) + places[next].longitude * part)) - 1;
            });
            const stops = [town, ...between, next];
            links.push(...stops.slice(1).flatMap((stop, index) => [stops[index], stop]));
        }
    }
    return { links: Int32Array.from(links), places };
}

test('lays the same network out the same every run', () => {
    const { links, places } = townGrid();

    assert.deepEqual(layOutNetwork(links, places), layOutNetwork(links, places));
});

test('draws a line that winds on the map straight', () => {
    const places = Array.from({ length: 12 }, (_, i) => at(50 + 0.03 * Math.sin(2 * i), 8 + 0.1 * i));
    const links = Int32Array.from(line(12));

    const layout = layOutNetwork(links, places);

    assert.ok(Math.max(...degreesOff(layout, links)) < 1);
    assert.ok(Math.abs(layout.y[11] - layout.y[0]) < 0.02 * (layout.x[11] - layout.x[0]), 'from west to east');
});

test('turns most lines of a network to multiples of 45 degrees', () => {
    const { links, places } = townGrid();

    const off = degreesOff(layOutNetwork(links, places), links);

    assert.ok(off.filter(degrees => degrees < 5).length > 0.9 * off.length, off.map(Math.round).join(' '));
});

test('leaves a link that skips stops out of the forces, but not one without stops beside it', () => {
    const places = [at(50, 8), at(50, 8.1), at(50.01, 8.2), at(50, 8.3), at(51, 9)];

    assert.deepEqual([...railLinks(Int32Array.from([...line(4), 0, 3, 3, 4]), places)], [...line(4), 3, 4]);
});

test('places a station without coordinates between its neighbours', () => {
    const places = [at(50, 8), at(50, 8.1), undefined, undefined, at(50, 8.4)];

    const layout = layOutNetwork(Int32Array.from(line(5)), places);

    assert.ok(layout.x.every((x, station) => station === 0 || x > layout.x[station - 1]), layout.x.join(' '));
});

test('sets separate parts apart, also those without coordinates', () => {
    const near = [at(50, 8), at(50, 8.1), at(50, 8.2), at(50.01, 8.1), at(50.01, 8.2)];
    const overSea = [at(40, -74), at(40, -74.1)];
    const parts = [[0, 1, 2], [3, 4], [5, 6], [7, 8, 9, 10], [11]];
    const places = [...near, ...overSea, undefined, undefined, undefined, undefined, undefined];
    const links = Int32Array.from([...line(3), ...line(2, 3), ...line(2, 5), ...line(4, 7)]);

    const layout = layOutNetwork(links, places);

    assert.ok([...layout.x, ...layout.y].every(Number.isFinite));
    assert.ok(layout.x[5] < layout.x[0], 'America lies in the west');
    for (const [index, part] of parts.entries()) {
        for (const other of parts.slice(index + 1)) {
            const apart = Math.min(...part.flatMap(a => other.map(b => lengthOf(layout, a, b))));
            assert.ok(apart >= PART_GAP - 2 * LINK_LENGTH, `${part} and ${other} are ${apart} apart`);
        }
    }
});

test('lays out a network without any coordinates', () => {
    const layout = layOutNetwork(Int32Array.from(line(4)), new Array(4).fill(undefined));

    assert.ok(Math.abs(lengthOf(layout, 0, 1) - LINK_LENGTH) < 0.2 * LINK_LENGTH);
});

test('writes the lines of the recorded sample', async () => {
    const sample = await readFile(new URL('backend/src/test/resources/graph-layout-sample.tsv', root), 'utf8');
    const stations = [['kappa:K1', 'Kappa Central', 'KA'], ['kappa:K2', 'Kappa East', 'KA']];

    assert.equal(encodeLayout(stations, [-30.2, 0.4], [0, -0.4]), sample);
});
