import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { MAP_GLYPHS_URL } from '../js/config.js';
import { setLanguage } from '../js/i18n.js';
import { landscapeStyle } from '../js/landscape-style.js';
import { boardStyle } from '../js/map-base.js';

const ORIGIN = 'https://example.org';
const BASE = { tiles: ['/tiles/base/abc/{z}/{x}/{y}.pbf'], minzoom: 0, maxzoom: 14, bounds: [-180, -85, 180, 85] };
const RAIL = { tiles: ['/tiles/rail/def/{z}/{x}/{y}.pbf'], minzoom: 4, maxzoom: 12, bounds: [9.5, 45.7, 22.9, 49.6] };
const colorOf = token => `colour of ${token}`;

/** The layers the base map's tiles have, as the page's part of scripts/base-tiles/BaseMapTiles.java names them. */
function tileLayers() {
    const docs = readFileSync(new URL('../../docs/architecture/data-pipeline.md', import.meta.url), 'utf8');
    const table = docs.split("## The base map's tiles")[1].split('| Layer |')[1].split('\n\n')[0];
    return table.split('\n').slice(2).flatMap(row => row.split('|')[1].match(/\w+/g));
}

function drawn(style, source) {
    return style.layers.filter(layer => layer.source === source);
}

test('each layer of the base map\'s tiles is drawn once, whole', () => {
    const layers = drawn(boardStyle({ base: BASE, rail: null }, ORIGIN, colorOf), 'base');

    assert.deepEqual(layers.map(layer => layer['source-layer']).sort(), tileLayers().sort());
    assert.deepEqual(layers.filter(layer => layer.filter), []);
});

test('the tiles come from the page\'s own origin, with their zoom levels and bounds and the credit', () => {
    const { base, 'rail-tiles': rail } = boardStyle({ base: BASE, rail: RAIL }, ORIGIN, colorOf).sources;

    assert.deepEqual(base.tiles, [`${ORIGIN}/tiles/base/abc/{z}/{x}/{y}.pbf`]);
    assert.deepEqual([base.minzoom, base.maxzoom, base.bounds], [0, 14, BASE.bounds]);
    assert.match(base.attribution, /&copy; OpenMapTiles.*Data from.*OpenStreetMap/);
    assert.deepEqual(rail.tiles, [`${ORIGIN}/tiles/rail/def/{z}/{x}/{y}.pbf`]);
});

test('every layer has its colours', () => {
    for (const { id, paint } of boardStyle({ base: BASE, rail: RAIL }, ORIGIN, colorOf).layers) {
        const colors = Object.entries(paint).filter(([property]) => property.endsWith('color'));
        assert.ok(colors.length > 0 && colors.every(([, color]) => color.startsWith('colour of --map-')), id);
    }
});

test('rail lies under the names, and without rail tiles the style has no rail', () => {
    const ids = boardStyle({ base: BASE, rail: RAIL }, ORIGIN, colorOf).layers.map(layer => layer.id);
    const without = boardStyle({ base: BASE, rail: null }, ORIGIN, colorOf);

    assert.ok(ids.indexOf('rail-tiles') < ids.indexOf('city'));
    assert.ok(ids.indexOf('country') < ids.indexOf('rail-tiles'));
    assert.deepEqual(Object.keys(without.sources), ['base']);
    assert.deepEqual(without.layers.filter(layer => layer.source === 'rail-tiles'), []);
});

test('cities and countries have their name in the page\'s language, else the English one', t => {
    t.after(() => setLanguage('en'));
    setLanguage('de');
    const labels = boardStyle({ base: BASE, rail: null }, ORIGIN, colorOf).layers.filter(layer => layer.type === 'symbol');

    assert.deepEqual(labels.map(layer => layer.id), ['city', 'city_large', 'country_minor', 'country_major']);
    for (const { layout } of labels) {
        assert.deepEqual(layout['text-field'], ['coalesce', ['get', 'name:de'], ['get', 'name']]);
    }
});

// #480: no host is asked for a letter
test('both maps take their label letters from the page\'s own address', () => {
    const bounds = [[0, 0], [1, 1]];

    assert.ok(MAP_GLYPHS_URL.startsWith('letters://'));
    assert.equal(boardStyle({ base: BASE, rail: null }, ORIGIN, colorOf).glyphs, MAP_GLYPHS_URL);
    assert.equal(landscapeStyle({ bounds, relief: null, colours: {} }).glyphs, MAP_GLYPHS_URL);
});

test('the style names no other host but in the credit', () => {
    const { sources, ...style } = boardStyle({ base: BASE, rail: RAIL }, ORIGIN, colorOf);
    const addresses = JSON.stringify([style, Object.values(sources).map(source => source.tiles)]);

    assert.deepEqual(addresses.match(/https?:\/\/[^/"]+/g), [ORIGIN, ORIGIN]);
});
