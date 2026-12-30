import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import vm from 'node:vm';
import { CATALOGUES, pickLanguage } from '../js/i18n.js';

const SCRIPT = readFileSync(new URL('../js/early.js', import.meta.url), 'utf8');

/** The page's root element after the script ran with these stored choices and browser languages. */
function runWith(stored, languages) {
    const classes = new Set();
    const root = { dataset: {}, classList: { add: name => classes.add(name), remove: name => classes.delete(name) } };
    vm.runInNewContext(SCRIPT, {
        document: { documentElement: root },
        localStorage: { getItem: key => stored[key] ?? null },
        navigator: { languages },
        setTimeout: () => {}
    });
    return { theme: root.dataset.theme, hidden: classes.has('is-untranslated'),
        introDismissed: classes.has('is-intro-dismissed') };
}

test('a stored dark theme is set before the modules load', () => {
    assert.equal(runWith({ 'railradius.theme': 'dark' }, ['en']).theme, 'dark');
    assert.equal(runWith({}, ['en']).theme, undefined);
});

test('a dismissed intro hint is left out before the first paint', () => {
    assert.equal(runWith({ 'railradius.introHintDismissed': 'true' }, ['en']).introDismissed, true);
    assert.equal(runWith({}, ['en']).introDismissed, false);
});

test('the page is hidden exactly when it will be translated', () => {
    for (const picked of [null, ...Object.keys(CATALOGUES), 'xx']) {
        for (const languages of [['de-AT', 'en'], ['en-US', 'de'], ['fr', 'de'], ['fr']]) {
            const stored = picked ? { 'railradius.language': picked } : {};
            assert.equal(runWith(stored, languages).hidden, pickLanguage(picked, languages) !== 'en',
                `${picked} ${languages}`);
        }
    }
});
