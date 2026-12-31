import { otherTheme, resolveTheme } from './theme-rules.js';
import { applyThemeColors } from './map.js';
import { icon } from './icons.js';
import { t } from './i18n.js';
import { readStored, store } from './util.js';

const STORAGE_KEY = 'railradius.theme';

function currentTheme() {
    return document.documentElement.dataset.theme;
}

/** Before the map is created, so it starts in the right colours. */
export function applyInitialTheme() {
    document.documentElement.dataset.theme = resolveTheme(readStored(STORAGE_KEY));
}

function setTheme(theme, button) {
    document.documentElement.dataset.theme = theme;
    // The button offers the other theme
    button.innerHTML = icon(theme === 'dark' ? 'sun' : 'moon');
    button.setAttribute('aria-label', t(theme === 'dark' ? 'theme.toLight' : 'theme.toDark'));
    applyThemeColors();
}

/** Adds the toggle to the shown page's buttons, by `addButton`. */
export function initThemeToggle(addButton) {
    const button = document.getElementById('themeToggle');
    addButton(button);
    button.hidden = false;
    setTheme(currentTheme(), button);
    button.addEventListener('click', () => {
        const theme = otherTheme(currentTheme());
        store(STORAGE_KEY, theme);
        setTheme(theme, button);
    });
}
