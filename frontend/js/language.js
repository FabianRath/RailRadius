// Puts the interface language (i18n.js) on the page: picked at start from the stored choice or the browser's
// languages, written into the [data-i18n] markup, and offered in the menu of the map's language button, which reloads
// the page in the picked language rather than redrawing every text a module has already written.
import { CATALOGUES, getLanguage, pickLanguage, regionName, setLanguage, t } from './i18n.js';
import { addMapButton } from './map.js';
import { icon } from './icons.js';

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
    const toggle = document.getElementById('languageToggle');
    const menu = document.getElementById('languageMenu');
    document.getElementById('languageOptions').replaceChildren(...Object.keys(CATALOGUES).map(languageOption));
    addMapButton(picker);
    picker.hidden = false;

    function setOpen(open) {
        menu.hidden = !open;
        toggle.setAttribute('aria-expanded', String(open));
    }
    toggle.addEventListener('click', () => setOpen(menu.hidden));
    // On the picker, so stopPropagation keeps the document-level Escape from also closing the journey
    picker.addEventListener('keydown', e => {
        if (e.key !== 'Escape' || menu.hidden) return;
        e.stopPropagation();
        setOpen(false);
        toggle.focus();
    });
    document.addEventListener('pointerdown', e => {
        if (!picker.contains(e.target)) setOpen(false);
    });
}

/** A language in its own name, so a reader finds theirs whatever the page shows now; the shown one is checked. */
function languageOption(language) {
    const option = document.createElement('button');
    option.type = 'button';
    option.className = 'language-option';
    option.lang = language;
    const name = document.createElement('span');
    name.textContent = CATALOGUES[language]['language.name'];
    option.append(name);
    if (language === getLanguage()) {
        option.setAttribute('aria-current', 'true');
        option.insertAdjacentHTML('beforeend', icon('check'));
    }
    option.addEventListener('click', () => {
        if (language === getLanguage()) return;
        storeLanguage(language);
        // The URL holds the last search (deep-link.js), so the reloaded page shows it again
        location.reload();
    });
    return option;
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
