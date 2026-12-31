// Shows one of the pages of js/pages.js: its bar and view, which the markup marks with data-page, and its title.
import { PAGES } from './pages.js';
import { controlGroup } from './map.js';
import { t } from './i18n.js';

/** Hides what belongs to another page, which also takes it out of reach of the keyboard. */
export function showPage(name) {
    document.querySelectorAll('[data-page]').forEach(element => { element.hidden = element.dataset.page !== name; });
    const { titleKey } = PAGES.find(page => page.name === name);
    document.title = titleKey ? `${t(titleKey)} · RailRadius` : 'RailRadius';
}

/**
 * Adds a button to the corner (.page-tools) of the shown page, one without the search's map, styled like the map's
 * (addMapButton).
 */
export function addPageButton(button) {
    document.querySelector('[data-page]:not([hidden]) .page-tools').append(controlGroup(button));
}
