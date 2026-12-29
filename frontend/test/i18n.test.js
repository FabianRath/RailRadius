import { glob, readFile } from 'node:fs/promises';
import { afterEach, test } from 'node:test';
import assert from 'node:assert/strict';
import {
    CATALOGUES, FALLBACK_LANGUAGE, dateName, dayMonthName, fmtNumber, pickLanguage, regionName, setLanguage, t,
    weekdayName
} from '../js/i18n.js';

afterEach(() => setLanguage(FALLBACK_LANGUAGE));

function placeholdersOf(message) {
    const texts = typeof message === 'string' ? [message] : Object.values(message);
    return [...new Set(texts.flatMap(text => [...text.matchAll(/\{(\w+)}/g)].map(match => match[1])))].sort();
}

test('every catalogue has exactly the English keys', () => {
    const englishKeys = Object.keys(CATALOGUES.en).sort();
    for (const [language, catalogue] of Object.entries(CATALOGUES)) {
        assert.deepEqual(Object.keys(catalogue).sort(), englishKeys, language);
    }
});

test('every translation has the English message\'s placeholders and plural shape', () => {
    for (const [language, catalogue] of Object.entries(CATALOGUES)) {
        for (const [key, english] of Object.entries(CATALOGUES.en)) {
            assert.deepEqual(placeholdersOf(catalogue[key]), placeholdersOf(english), `${language} ${key}`);
            assert.equal(typeof catalogue[key], typeof english, `${language} ${key}`);
            if (typeof english !== 'string') assert.ok(catalogue[key].other, `${language} ${key} has no other form`);
        }
    }
});

test('a stored choice wins over the browser languages', () => {
    assert.equal(pickLanguage('en', ['de-DE', 'de']), 'en');
});

test('without a stored choice the first browser language we have is picked by its primary subtag', () => {
    assert.equal(pickLanguage(null, ['fr-FR', 'de-AT', 'en']), 'de');
});

test('an unknown stored choice and unknown browser languages fall back to English', () => {
    assert.equal(pickLanguage('xx', ['fr', 'it']), 'en');
    assert.equal(pickLanguage('toString', []), 'en');
    assert.equal(pickLanguage(null, undefined), 'en');
});

test('placeholders are filled and numbers formatted in the language', () => {
    setLanguage('de');
    assert.equal(t('loading.found', { count: 1234 }), '1.234 Bahnhöfe gefunden');
    assert.equal(t('journey.changeAt', { station: 'Wien Hbf' }), 'Umstieg in Wien Hbf');
});

test('the plural form follows the count', () => {
    assert.equal(t('changes', { count: 1 }), '1 change');
    assert.equal(t('changes', { count: 2 }), '2 changes');
    assert.equal(t('changes', { count: 0 }), '0 changes');
});

test('a key the language lacks shows the English message', () => {
    const german = CATALOGUES.de;
    const saved = german['journey.direct'];
    delete german['journey.direct'];
    try {
        setLanguage('de');
        assert.equal(t('journey.direct'), 'direct');
    } finally {
        german['journey.direct'] = saved;
    }
});

test('a key no catalogue has shows nothing rather than the key', context => {
    context.mock.method(console, 'error', () => {});
    assert.equal(t('no.such.key'), '');
});

test('an unknown language is set as English', () => {
    setLanguage('xx');
    assert.equal(t('board.go'), 'Go');
});

test('numbers, countries and weekdays are named in the language', () => {
    setLanguage('de');
    assert.equal(fmtNumber(12345), '12.345');
    assert.equal(regionName('AT'), 'Österreich');
    assert.equal(weekdayName(1), 'Mo');
    setLanguage('en');
    assert.equal(regionName('AT'), 'Austria');
    assert.equal(weekdayName(7), 'Sun');
});

test('a date keeps its day west of Greenwich', () => {
    const zone = process.env.TZ;
    process.env.TZ = 'America/New_York';
    try {
        assert.equal(dateName('2026-12-04'), 'Fri, Dec 4');
        assert.equal(dayMonthName('2026-12-04'), 'Dec 4');
    } finally {
        // Assigning undefined would set the text "undefined"
        if (zone === undefined) delete process.env.TZ;
        else process.env.TZ = zone;
    }
});

test('a region code the browser does not know is shown as it is', () => {
    assert.equal(regionName('not a code'), 'not a code');
});

test('every key the page asks for is in the catalogue, and every key of the catalogue is asked for', async () => {
    const root = new URL('../', import.meta.url);
    const paths = ['index.html', ...await Array.fromAsync(glob('js/**/*.js', { cwd: root }))]
        .filter(path => !/i18n[\\/]/.test(path));
    const sources = (await Promise.all(paths.map(path => readFile(new URL(path.replaceAll('\\', '/'), root), 'utf8'))))
        .join('\n').replace(/^\s*\/\/.*$/gm, '');

    const asked = [...sources.matchAll(/(?:\bt\(|data-i18n(?:-[a-z-]+)?=)\s*['"]([\w.]+)['"]/g)].map(match => match[1]);
    assert.ok(asked.length > 100);
    assert.deepEqual(asked.filter(key => !(key in CATALOGUES.en)), []);
    // The server's refusals are looked up by their reason
    const unasked = Object.keys(CATALOGUES.en).filter(key => !key.startsWith('refusal.')
        && !sources.includes(`'${key}'`) && !sources.includes(`"${key}"`));
    assert.deepEqual(unasked, []);
});
