import { afterEach, test } from 'node:test';
import assert from 'node:assert/strict';
import { bestMatch, isSearchable, nextMarked, suggestions } from '../js/search-rules.js';
import { setStationNames } from '../js/station-names.js';

// Stations as the search answers them, best connected first, with the full data's names, places and connections
const station = (id, name, latitude, longitude, connections) => ({ id, name, latitude, longitude, connections });
const KOELN = station('germany:1', 'Köln Hbf', 50.94, 6.96, 4966);
const DEUTZ = station('germany:2', 'Köln Messe/Deutz Bf', 50.94, 6.98, 3688);
const THUN = station('switzerland:1', 'Thun', 46.75, 7.63, 681);
const BETHUNE = station('france:1', 'Béthune', 50.52, 2.64, 294);
const VENICE = station('italy:1', 'Venezia Mestre', 45.48, 12.23, 924);
const NICE = station('france:2', 'Nice-Ville', 43.70, 7.26, 771);
const NICE_AIRPORT = station('france:3', 'Nice Saint-Augustin', 43.67, 7.22, 490);
const NIZZA_DI_SICILIA = station('italy:2', 'Nizza di Sicilia', 38.00, 15.41, 51);
const NEWPORT_WALES = station('great-britain:1', 'Newport', 51.59, -3.00, 1818);
const NEWPORT_AUSTRALIA = station('victoria:1', 'Newport Railway Station', -37.84, 144.88, 555);
const OXFORD_ROAD_IN_MANCHESTER = station('great-britain:2', 'Manchester Oxford Road', 53.47, -2.24, 1287);
const OXFORD = station('great-britain:3', 'Oxford', 51.75, -1.27, 1249);

const matchOf = (typed, ...stations) => bestMatch(stations, typed, typed);

afterEach(() => setStationNames({}));

test('a town stands for its best connected station', () => {
    assert.equal(matchOf('Köln', KOELN, DEUTZ), KOELN);
});

test('a station name counts without its accents, signs and capitals', () => {
    assert.equal(matchOf('koln hbf', KOELN), KOELN);
    assert.equal(matchOf(' koln  messe deutz bf', KOELN, DEUTZ), DEUTZ);
});

test('the station with exactly the typed name wins over a better connected one listed before it', () => {
    const filiasi = station('romania:1', 'Filiași', 44.55, 23.51, 66);
    const iasi = station('romania:2', 'Iași', 47.17, 27.57, 133);
    assert.equal(matchOf('Thun', BETHUNE, THUN), THUN);
    assert.equal(matchOf('Oxford', OXFORD_ROAD_IN_MANCHESTER, OXFORD), OXFORD);
    assert.equal(matchOf('iasi', filiasi, iasi), iasi);
});

test('a town wins over names that only contain its letters', () => {
    const szombathely = station('hungary:1', 'Szombathely', 47.24, 16.63, 195);
    const bath = station('great-britain:4', 'Bath Spa', 51.38, -2.36, 1125);
    assert.equal(matchOf('Nice', VENICE, NICE, NICE_AIRPORT), NICE);
    assert.equal(matchOf('Bath', szombathely, bath), bath);
});

test('a station is found by the name shown in the interface language and by its own', () => {
    setStationNames({ [NICE.id]: 'Nizza-Ville', [VENICE.id]: 'Venedig Mestre' });
    assert.equal(matchOf('Nizza', NICE, NIZZA_DI_SICILIA), NICE);
    assert.equal(matchOf('Nice', VENICE, NICE), NICE);
    assert.equal(matchOf('Venedig Mestre', VENICE), VENICE);
    assert.equal(matchOf('Venezia Mestre', VENICE), VENICE);
});

test('towns of one name are left to the visitor, unless one is clearly the bigger', () => {
    const neustadt = station('germany:3', 'Neustadt, Hauptbahnhof', 49.35, 8.14, 501);
    const neustadtDosse = station('germany:4', 'Neustadt (Dosse), Bahnhof', 52.85, 12.45, 249);
    const waterlooBelgium = station('belgium:1', 'Waterloo', 50.72, 4.38, 503);
    const waterlooLiverpool = station('great-britain:5', 'Waterloo', 53.47, -3.03, 349);
    const porto = station('portugal:1', 'Porto Campanha', 41.15, -8.58, 401);
    const marghera = station('italy:5', 'Venezia Porto Marghera', 45.47, 12.26, 249);
    assert.equal(matchOf('Neustadt', neustadt, neustadtDosse), null);
    assert.equal(matchOf('Porto', porto, marghera), null);
    assert.equal(matchOf('Waterloo', waterlooBelgium, waterlooLiverpool), null);
    assert.equal(matchOf('Newport', NEWPORT_WALES, NEWPORT_AUSTRALIA), NEWPORT_WALES);
});

test('a small station with exactly the typed name is not taken where a far bigger one may be meant', () => {
    const londonBridge = station('great-britain:6', 'London Bridge', 51.51, -0.09, 8733);
    const londonOntario = station('via-rail:1', 'London', 42.98, -81.25, 24);
    assert.equal(matchOf('London', londonBridge, londonOntario), null);
});

test('a far bigger station found by a name the page does not know leaves the choice to the visitor', () => {
    assert.equal(matchOf('Nizza', NICE, NIZZA_DI_SICILIA), null);
});

test('a town whose first result is not its best connected station is left to the visitor', () => {
    const syd = station('denmark:1', 'København Syd St.', 55.65, 12.52, 1813);
    const copenhagen = station('denmark:2', 'København H', 55.67, 12.56, 3537);
    assert.equal(matchOf('København', syd, copenhagen), null);
    assert.equal(matchOf('København Syd St.', syd, copenhagen), syd);
});

test('a better connected station known by a name the page does not know is not passed over', () => {
    const midi = station('belgium:2', 'Bruxelles-Midi', 50.84, 4.34, 6445);
    const airport = station('belgium:3', 'Brussels Airport-Zaventem', 50.90, 4.48, 1581);
    const cologneInItaly = station('italy:6', 'Cologne', 45.58, 9.94, 38);
    assert.equal(matchOf('Brussels', midi, airport), null);
    assert.equal(matchOf('Cologne', KOELN, cologneInItaly), null);
});

test('letters inside a word are no match, not even of the only result', () => {
    const vigo = station('spain:1', 'Vigo Urzaiz', 42.23, -8.71, 61);
    const rovigo = station('italy:7', 'Rovigo', 45.07, 11.78, 258);
    const kirkikievler = station('turkey:1', 'Kırkikievler Ht', 41.6, 32.5, 12);
    assert.equal(matchOf('Vigo', rovigo, vigo), vigo);
    assert.equal(matchOf('Kiev', kirkikievler), null);
});

test('the only result counts too where the text begins a word of its name or is not in it', () => {
    assert.equal(matchOf('Köl', KOELN), KOELN);
    assert.equal(matchOf('Köln Hauptbahnhof', KOELN), KOELN);
});

test('the only result is not taken when none of the typed words is in its name', () => {
    const ondres = station('france:4', 'Ondres', 43.56, -1.44, 24);
    const frankfurt = station('germany:5', 'Frankfurt (Main) Hauptbahnhof', 50.11, 8.66, 7238);
    assert.equal(matchOf('Londres', ondres), null);
    assert.equal(matchOf('Frankfurt Hbf', frankfurt), frankfurt);
});

test('several results without the text as whole words stand for no station', () => {
    const portogruaro = station('italy:3', 'Portogruaro Caorle', 45.78, 12.83, 192);
    const portofino = station('italy:4', 'S.Margherita Ligure Portofino', 44.34, 9.22, 275);
    assert.equal(matchOf('Porto', portogruaro, portofino), null);
});

test('a text without a match, with a failed search or changed meanwhile stands for no station', () => {
    assert.equal(matchOf('Kxln'), null);
    assert.equal(bestMatch(null, 'Köln', 'Köln'), null);
    assert.equal(bestMatch([KOELN], 'Köln', 'Kölleda'), null);
});

test('the station with the typed name is listed first, above a better connected one', () => {
    const parkway = station('great-britain:4', 'Oxford Parkway', 51.80, -1.27, 300);
    assert.deepEqual(suggestions([OXFORD_ROAD_IN_MANCHESTER, OXFORD, parkway], 'oxford'),
        [OXFORD, OXFORD_ROAD_IN_MANCHESTER, parkway]);
});

test('the results of a half-typed name stay in the order of the search', () => {
    assert.deepEqual(suggestions([KOELN, DEUTZ], 'Köl'), [KOELN, DEUTZ]);
    assert.deepEqual(suggestions([], 'Köl'), []);
});

test('the arrow keys walk the results and go around the ends', () => {
    assert.equal(nextMarked(-1, 1, 3), 0);
    assert.equal(nextMarked(-1, -1, 3), 2);
    assert.equal(nextMarked(0, 1, 3), 1);
    assert.equal(nextMarked(2, 1, 3), 0);
    assert.equal(nextMarked(0, -1, 3), 2);
});

test('one character is enough to search where one can be a whole name', () => {
    assert.deepEqual(['津', '堺', 'a', 'ab', ''].map(isSearchable), [true, true, false, true, false]);
});

test('a city is meant by its name, also where a station of it has the same name (#423)', () => {
    const main = station('china:1', 'Beijingxi', 39.90, 116.32, 423);
    const namesake = station('china:2', 'Beijing', 39.90, 116.42, 158);
    const city = { ...station('city:beijing', 'Beijing', 39.90, 116.32, 1376), cityStations: [main, namesake] };
    assert.equal(matchOf('beijing', city, main, namesake), city);
    assert.equal(matchOf('Beijingxi', main), main);
});
