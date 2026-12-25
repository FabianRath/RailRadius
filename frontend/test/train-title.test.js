import test from 'node:test';
import assert from 'node:assert/strict';
import { trainTitle } from '../js/train-title.js';

const title = (trainName, trainNumber) => trainTitle({ trainName, trainNumber });

test('a line keeps its name, with the train number behind it', () => {
    assert.equal(title('RB10', '25651'), 'RB10 (25651)');
    assert.equal(title('S4', 'S 5584'), 'S4 (5584)');
});

test('a Swiss line number is no train number', () => {
    assert.equal(title('IC5', '5'), 'IC5');
    assert.equal(title('RE', '36'), 'RE 36');
});

test('a category comes before the number', () => {
    assert.equal(title('FR', '9681'), 'FR 9681');
    assert.equal(title('AVE INT', '9725'), 'AVE INT 9725');
    assert.equal(title('TER', 'C50'), 'TER C50');
    assert.equal(title('TGV', 'TGV 10465'), 'TGV 10465');
});

test('an internal line code is left out where the number has its category', () => {
    assert.equal(title('A10-1', 'RJ 658'), 'RJ 658');
    assert.equal(title('33', 'ICE 2310'), 'ICE 2310');
    assert.equal(title('807A', 'TGV INOUI 2451'), 'TGV INOUI 2451');
});

test('a name that has the number is the title', () => {
    assert.equal(title('Ex 42', '42'), 'Ex 42');
    assert.equal(title('G106', 'G106'), 'G106');
});

test('a category of two trains is one category', () => {
    assert.equal(title('IC', 'EC/IC 231 Gedania'), 'EC/IC 231 Gedania');
});

test('a name that ends in the number keeps it once', () => {
    assert.equal(title('EC 342 BARTÓK BÉLA', '342'), 'EC 342 BARTÓK BÉLA');
    assert.equal(title('EC 342 BARTÓK BÉLA', 'EC 342'), 'EC 342 BARTÓK BÉLA');
});

test('a line without a train number is the title', () => {
    assert.equal(title('RER B', null), 'RER B');
});

test('a brand comes before the number', () => {
    assert.equal(title('ZOU!', '17466'), 'ZOU! 17466');
});

test('a route description is no train name', () => {
    assert.equal(title('Rijeka - Zagreb Glavni kolodvor', '701'), 'Train 701');
});

test('a bare number is a train number from three digits on', () => {
    assert.equal(title('40223', null), 'Train 40223');
    assert.equal(title('40', null), '40');
    assert.equal(title(null, null), 'Train');
});

test('a train joined from two lines shows both, or its number where that has the category', () => {
    assert.equal(title('S2 / REX7', '22747'), 'S2 / REX7 (22747)');
    assert.equal(title('Alamein / Belgrave', null), 'Alamein / Belgrave');
    assert.equal(title('90 / IC', 'IC 260'), 'IC 260');
});
