import { test } from 'node:test';
import assert from 'node:assert/strict';
import { MAP_GLYPHS_URL } from '../js/config.js';
import { landscapeStyle } from '../js/landscape-style.js';
import { boardStyle } from '../js/map-base.js';
import { withLatinLabels } from '../js/map-labels.js';

const WITHOUT_LOCAL_SCRIPT = ['coalesce', ['get', 'name_en'], ['get', 'name']];
const BOTH_SCRIPTS = ['case', ['has', 'name:nonlatin'],
    ['concat', ['get', 'name:latin'], '\n', ['get', 'name:nonlatin']], WITHOUT_LOCAL_SCRIPT];

function style(...layers) {
    return { version: 8, sources: {}, layers };
}

test('a label in two scripts keeps only its Latin name', () => {
    const [layer] = withLatinLabels(style({ id: 'place_city', type: 'symbol', layout: { 'text-field': BOTH_SCRIPTS,
        'text-font': ['Noto Sans Regular'] } })).layers;

    assert.deepEqual(layer.layout['text-field'],
        ['case', ['has', 'name:nonlatin'], ['get', 'name:latin'], WITHOUT_LOCAL_SCRIPT]);
    assert.deepEqual(layer.layout['text-font'], ['Noto Sans Regular']);
});

test('other labels and layers stay as they are', () => {
    const motorway = { id: 'highway_name_motorway', type: 'symbol', layout: { 'text-field': ['to-string', ['get', 'ref']] } };
    const water = { id: 'water', type: 'fill', paint: { 'fill-color': 'blue' } };

    assert.deepEqual(withLatinLabels(style(motorway, water)).layers, [motorway, water]);
});

test('the base style loses its clutter and keeps the rail and the names to find the way by', () => {
    const kept = ['background', 'water', 'railway', 'railway_minor', 'railway_transit', 'boundary_state',
        'place_city', 'place_city_large', 'place_country_major'];
    const clutter = ['road_path', 'highway_minor', 'building', 'railway_dashline', 'railway_minor_dashline',
        'water_name', 'landcover_wood', 'place_town', 'place_village'];
    const shown = boardStyle(style(...[...kept, ...clutter].map(id => ({ id }))));

    assert.deepEqual(shown.layers.map(layer => layer.id), kept);
});

test('the base style asks for no sprite, and its cities for no icon', () => {
    const city = { id: 'place_city', type: 'symbol', layout: { 'icon-image': 'circle-11', 'text-size': 10 } };

    const shown = boardStyle({ ...style(city), sprite: 'https://tiles.example/sprites/ofm' });

    assert.equal('sprite' in shown, false);
    assert.deepEqual(shown.layers[0].layout, { 'text-size': 10 });
});

// #480: the map host is asked for no letter
test('both maps take their label letters from the page\'s own address', () => {
    const bounds = [[0, 0], [1, 1]];
    const host = { ...style(), glyphs: 'https://example.org/{fontstack}/{range}.pbf' };

    assert.ok(MAP_GLYPHS_URL.startsWith('letters://'));
    assert.equal(boardStyle(host).glyphs, MAP_GLYPHS_URL);
    assert.equal(landscapeStyle({ bounds, relief: null, colours: {} }).glyphs, MAP_GLYPHS_URL);
});
