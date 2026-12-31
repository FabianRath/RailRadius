import { afterEach, test } from 'node:test';
import assert from 'node:assert/strict';
import { listedStations, namelessFor, SORT_ORDERS } from '../js/result-list-rules.js';
import { FALLBACK_LANGUAGE, setLanguage } from '../js/i18n.js';
import { setStationNames } from '../js/station-names.js';

afterEach(() => {
    setLanguage(FALLBACK_LANGUAGE);
    setStationNames({});
});

function station(stopId, stopName, country, transfers, totalDurationMinutes) {
    return { stopId, stopName, country, transfers, totalDurationMinutes };
}

const KREMS = station('at:1', 'Krems an der Donau', 'AT', 1, 70);
const MEIDLING = station('at:2', 'Wien Meidling', 'AT', 0, 40);
const GYOR = station('hu:1', 'Győr', 'HU', 2, 70);
const BRATISLAVA = station('sk:1', 'Bratislava hl.st.', 'SK', 1, 90);
const STATIONS = [KREMS, MEIDLING, GYOR, BRATISLAVA];

function ids(stations) {
    return stations.map(s => s.stopId);
}

test('by journey time the fastest come first, an equal time going to the one with fewer changes', () => {
    assert.deepEqual(ids(listedStations(STATIONS, SORT_ORDERS.time, '')), ['at:2', 'at:1', 'hu:1', 'sk:1']);
});

test('stations of the network reach, without journey times, are listed by changes, then by name (#281)', () => {
    const reach = [KREMS, MEIDLING, GYOR, BRATISLAVA].map(s => ({ ...s, totalDurationMinutes: undefined }));
    assert.deepEqual(ids(listedStations(reach, SORT_ORDERS.changes, '')), ['at:2', 'sk:1', 'at:1', 'hu:1']);
});

test('by changes the direct ones come first, an equal count going to the faster one', () => {
    assert.deepEqual(ids(listedStations(STATIONS, SORT_ORDERS.changes, '')), ['at:2', 'at:1', 'sk:1', 'hu:1']);
});

test('stations equal in time and changes are listed by name, and one without a time comes last', () => {
    const untimed = station('at:3', 'Amstetten', 'AT', 0, null);
    const twin = station('at:4', 'Baden', 'AT', 1, 70);

    assert.deepEqual(ids(listedStations([untimed, KREMS, twin], SORT_ORDERS.time, '')), ['at:4', 'at:1', 'at:3']);
});

test('sorting leaves the given list as it was', () => {
    const given = [...STATIONS];

    listedStations(given, SORT_ORDERS.changes, '');

    assert.deepEqual(given, STATIONS);
});

test('the filter matches part of a name, ignoring case and accents', () => {
    assert.deepEqual(ids(listedStations(STATIONS, SORT_ORDERS.time, 'gyo')), ['hu:1']);
    assert.deepEqual(ids(listedStations(STATIONS, SORT_ORDERS.time, '  MEID ')), ['at:2']);
});

test('the filter matches the name in the interface language and the station\'s own name', () => {
    setStationNames({ 'at:2': 'Vienna Meidling' });

    assert.deepEqual(ids(listedStations(STATIONS, SORT_ORDERS.time, 'vienna')), ['at:2']);
    assert.deepEqual(ids(listedStations(STATIONS, SORT_ORDERS.time, 'wien')), ['at:2']);
});

test('the filter matches letters that carry no separate accent', () => {
    const stations = ['Łódź', 'Tromsø', 'Đà Nẵng', 'Næstved', 'Gießen']
        .map(name => station(name, name, 'PL', 0, 1));

    for (const typed of ['lodz', 'tromso', 'da nang', 'naestved', 'giessen']) {
        assert.equal(listedStations(stations, SORT_ORDERS.time, typed).length, 1, typed);
    }
});

test('the filter matches a whole country code and the country\'s name in the interface language', () => {
    assert.deepEqual(ids(listedStations(STATIONS, SORT_ORDERS.time, 'sk')), ['sk:1']);
    assert.deepEqual(ids(listedStations(STATIONS, SORT_ORDERS.time, 'hungar')), ['hu:1']);

    setLanguage('de');
    assert.deepEqual(ids(listedStations(STATIONS, SORT_ORDERS.time, 'osterreich')), ['at:2', 'at:1']);
});

test('a filter of only spaces keeps every station', () => {
    assert.equal(listedStations(STATIONS, SORT_ORDERS.time, '   ').length, STATIONS.length);
});

// Stations that came by number (#481) are named only as far as the rows need it
test('the first rows need the names of their stations and of all that tie with the last', () => {
    const reached = [station('a', undefined, undefined, 0, 40), station('b', undefined, undefined, 1, 70),
        station('c', 'Graz', 'AT', 1, 70), station('d', undefined, undefined, 1, 70),
        station('e', undefined, undefined, 1, 90)];

    assert.deepEqual(ids(namelessFor(reached, SORT_ORDERS.time, '', 2)), ['a', 'b', 'd']);
    assert.deepEqual(ids(namelessFor(reached, SORT_ORDERS.changes, '', 1)), ['a']);
});

test('a filter text looks at every name, and so does a list that shows them all', () => {
    const reached = [station('a', undefined, undefined, 0, 40), station('b', undefined, undefined, 1, 70)];

    assert.deepEqual(ids(namelessFor(reached, SORT_ORDERS.time, 'gr', 1)), ['a', 'b']);
    assert.deepEqual(ids(namelessFor(reached, SORT_ORDERS.time, ' ', 2)), ['a', 'b']);
});

test('the stations of the network reach, without journey times, tie by their changes alone', () => {
    const reached = [station('a', undefined, undefined, 0), station('b', undefined, undefined, 0),
        station('c', undefined, undefined, 1)];

    assert.deepEqual(ids(namelessFor(reached, SORT_ORDERS.changes, '', 1)), ['a', 'b']);
});
