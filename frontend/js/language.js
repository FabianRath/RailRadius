// Puts the interface language (i18n.js) on the page: picked at start from the stored choice or the browser's
// languages, written into the [data-i18n] markup, and offered in the map's language picker, which reloads the page
// in the picked language rather than redrawing every text a module has already written.
import { CATALOGUES, getLanguage, pickLanguage, regionName, setLanguage, t } from './i18n.js';
import { addMapButton } from './map.js';

const STORAGE_KEY = 'railradius.language';
// data-i18n-<attribute>="key" sets that attribute to the key's message, data-i18n="key" the text
const TRANSLATED_ATTRIBUTES = ['placeholder', 'title', 'aria-label', 'href'];

/** Before any module writes a text, so all of them write in the language. */
export function applyInitialLanguage() {
    setLanguage(pickLanguage(readStoredLanguage(), navigator.languages));
    document.documentElement.lang = getLanguage();
    translatePage();
}

/** Adds the picker to the map controls; call after the map has loaded. */
export function initLanguagePicker() {
    const picker = document.getElementById('languagePicker');
    const select = document.getElementById('languageSelect');
    // Each language in its own name, so a reader finds theirs whatever the page shows now
    select.replaceChildren(...Object.entries(CATALOGUES).map(([code, catalogue]) =>
        new Option(catalogue['language.name'], code, false, code === getLanguage())));
    addMapButton(picker);
    picker.hidden = false;
    select.addEventListener('change', () => {
        storeLanguage(select.value);
        // The URL holds the last search (deep-link.js), so the reloaded page shows it again
        location.reload();
    });
}

function translatePage() {
    document.querySelectorAll('[data-i18n]').forEach(element => { element.textContent = t(element.dataset.i18n); });
    TRANSLATED_ATTRIBUTES.forEach(attribute => {
        document.querySelectorAll(`[data-i18n-${attribute}]`).forEach(element => {
            element.setAttribute(attribute, t(element.getAttribute(`data-i18n-${attribute}`)));
        });
    });
    document.querySelectorAll('[data-region]').forEach(element => {
        element.textContent = regionName(element.dataset.region);
    });
}

function readStoredLanguage() {
    try {
        return localStorage.getItem(STORAGE_KEY);
    } catch {
        return null;
    }
}

// Only an explicit pick is stored: without one, the browser's languages keep deciding
function storeLanguage(language) {
    try {
        localStorage.setItem(STORAGE_KEY, language);
    } catch {
        // Storage blocked (private mode): the reloaded page falls back to the browser's languages
    }
}
