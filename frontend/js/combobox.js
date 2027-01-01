// A text field with a list of suggestions under it, as the search's From field and the graph page's station field are:
// the list's markup, the marked suggestion and the keys.
import { nextMarked } from './search-rules.js';
import { countryBadgeHtml, escapeHtml } from './util.js';

// The keyCode of a key an input method took
const INPUT_METHOD_KEY = 229;

/** A suggestion; `data` holds the data- attributes a pick is read from. */
export function optionHtml({ id, name, country, detail, data }) {
    const attributes = Object.entries(data).map(([key, value]) => ` data-${key}="${escapeHtml(value)}"`).join('');
    return `<div class="station-item" role="option" id="${id}" aria-selected="false"${attributes}>`
        + `<div class="station-name">${escapeHtml(name)}${countryBadgeHtml(country)}</div>`
        + `<div class="station-id">${escapeHtml(detail)}</div>`
        + '</div>';
}

export function listboxHtml(id, label, options) {
    return `<div class="station-list" role="listbox" id="${id}" aria-label="${escapeHtml(label)}">`
        + `${options.join('')}</div>`;
}

/** Puts the list, a message or nothing under the field. */
export function showList(input, results, html) {
    results.innerHTML = html;
    input.setAttribute('aria-expanded', String(optionsOf(results).length > 0));
    input.removeAttribute('aria-activedescendant');
}

export function optionsOf(results) {
    return [...results.querySelectorAll('.station-item')];
}

export function markedOption(results) {
    return results.querySelector('.station-item[aria-selected="true"]');
}

/** The marked suggestion if the visitor marked it, not the page. */
export function chosenOption(results) {
    return results.querySelector('.station-item[aria-selected="true"]:not([data-offered])');
}

/** Marks the suggestion at the index for Enter, -1 for none; `isOffer` if the page does so, not the visitor. */
export function markOption(input, results, index, isOffer = false) {
    const options = optionsOf(results);
    options.forEach((option, i) => {
        option.setAttribute('aria-selected', String(i === index));
        option.toggleAttribute('data-offered', isOffer && i === index);
    });
    input.removeAttribute('aria-activedescendant');
    if (!options[index]) return;
    options[index].scrollIntoView({ block: 'nearest' });
    input.setAttribute('aria-activedescendant', options[index].id);
}

/** The field's keys: the arrows mark a suggestion, Escape calls close(), Enter calls enter(). */
export function onComboboxKey(event, input, results, { close, enter }) {
    // While an input method composes a word (Japanese), its keys are not for the list. In Safari until 2026 the
    // Enter that ends the word came after the composition, told only by its keyCode (WebKit bug 165004)
    if (event.isComposing || event.keyCode === INPUT_METHOD_KEY) return;
    if (event.key === 'Escape') {
        event.stopPropagation();
        close();
    } else if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
        const options = optionsOf(results);
        if (options.length === 0) return;
        event.preventDefault();
        const step = event.key === 'ArrowDown' ? 1 : -1;
        markOption(input, results, nextMarked(options.indexOf(markedOption(results)), step, options.length));
    } else if (event.key === 'Enter') {
        enter();
    }
}

/** A click anywhere but in `container`, the field with its list, closes the list. */
export function closeOnOutsideClick(container, close) {
    document.addEventListener('click', event => {
        if (!container.contains(event.target)) close();
    });
}
