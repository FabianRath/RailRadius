import { test } from 'node:test';
import assert from 'node:assert/strict';
import { coveredHomeCountry, exampleStation, guessHomeCountry, pickExampleStation } from '../js/home-country.js';

test('the time zone gives the home country', () => {
    assert.equal(guessHomeCountry('Europe/Vienna', ['en-US']), 'AT');
});

test('the time zone wins over the language region', () => {
    assert.equal(guessHomeCountry('Europe/Zurich', ['de-DE']), 'CH');
});

test('an unknown time zone falls back to the first language with a region', () => {
    assert.equal(guessHomeCountry('America/Lima', ['de', 'fr-BE', 'en-GB']), 'BE');
});

test('a language with a POSIX modifier still gives its region', () => {
    assert.equal(guessHomeCountry('Etc/Unknown', ['en-US@posix']), 'US');
});

test('neither a known time zone nor a language region gives no home country', () => {
    assert.equal(guessHomeCountry('UTC', ['de', 'en']), null);
});

test('Vietnam is guessed under both of its time zone names and has its own example', () => {
    assert.equal(guessHomeCountry('Asia/Ho_Chi_Minh', ['en']), 'VN');
    assert.equal(guessHomeCountry('Asia/Saigon', ['en']), 'VN');
    assert.equal(exampleStation('VN').country, 'VN');
});

test('a covered home country is kept', () => {
    assert.equal(coveredHomeCountry(['AT', 'DE', 'HU'], 'DE'), 'DE');
});

test('an uncovered or unknown home country is dropped', () => {
    assert.equal(coveredHomeCountry(['AT', 'HU'], 'DE'), null);
    assert.equal(coveredHomeCountry(['AT', 'HU'], null), null);
});

test('the example station is the home country one', () => {
    assert.equal(exampleStation('CZ').country, 'CZ');
});

test('a home country without an example gets the default one', () => {
    assert.deepEqual(exampleStation('PE'), { name: 'Krems Bahnhof', country: 'AT' });
    assert.deepEqual(exampleStation(null), { name: 'Krems Bahnhof', country: 'AT' });
});

test('the example picks the exact name in its country before better-connected ones', () => {
    const results = [
        { name: 'Krems an der Donau', country: 'AT' },
        { name: 'Krems Bahnhof', country: 'AT' },
    ];
    assert.equal(pickExampleStation(results, exampleStation('AT')), results[1]);
});

test('without an exact name the example is the first result in its country', () => {
    const results = [
        { name: 'Olomouc Street', country: 'SK' },
        { name: 'Olomouc hlavní nádraží', country: 'CZ' },
        { name: 'Olomouc-Nové Sady', country: 'CZ' },
    ];
    assert.equal(pickExampleStation(results, { name: 'Olomouc', country: 'CZ' }), results[1]);
});

test('no result in the example country picks nothing', () => {
    assert.equal(pickExampleStation([{ name: 'Olomouc', country: 'SK' }], { name: 'Olomouc', country: 'CZ' }), null);
});
