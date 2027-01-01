// A page's own station field, which finds among the stations the page has; the search's From field asks the server
// (js/search.js). Accessible as that one is (js/combobox.js).
import {
    closeOnOutsideClick, listboxHtml, markedOption, markOption, onComboboxKey, optionHtml, showList
} from './combobox.js';
import { escapeHtml, isTouchScreen, selectForMouse } from './util.js';
import { t } from './i18n.js';

const SUGGESTIONS = 20;

/**
 * `matches(query, limit)` answers the positions of the stations to suggest, best first; `describe(position)` their
 * { name, country, detail }; `pick(position)` gets the chosen one. Answers { show(name) }, which puts a name the page
 * chose itself into the field.
 */
export function initStationField({ input, results }, { matches, describe, pick }) {
    const close = () => showList(input, results, '');

    function choose(position) {
        input.value = describe(position).name;
        close();
        pick(position);
    }

    function suggest() {
        const found = input.value.trim() ? matches(input.value, SUGGESTIONS) : [];
        if (found.length === 0) {
            showList(input, results, input.value.trim()
                ? `<div class="no-results" role="status">${escapeHtml(t('search.noResults'))}</div>` : '');
            return;
        }
        const options = found.map((position, index) => optionHtml({
            id: `${input.id}-option-${index}`, ...describe(position), data: { position },
        }));
        const listId = input.getAttribute('aria-controls');
        showList(input, results, listboxHtml(listId, input.labels[0].textContent, options));
    }

    function chooseMarked() {
        const marked = markedOption(results);
        const position = marked ? Number(marked.dataset.position) : matches(input.value, 1)[0];
        if (position === undefined) return;
        choose(position);
        // The keyboard of a phone stays open as long as the field has the focus, over the view that shows the station
        if (isTouchScreen()) input.blur();
    }

    input.addEventListener('input', () => {
        suggest();
        markOption(input, results, 0, true);
    });
    // Selected on focus, so typing replaces the shown station
    input.addEventListener('focus', () => selectForMouse(input));
    input.addEventListener('keydown', event => onComboboxKey(event, input, results, { close, enter: chooseMarked }));
    results.addEventListener('click', event => {
        const option = event.target.closest('.station-item');
        if (option) choose(Number(option.dataset.position));
    });
    closeOnOutsideClick(input.closest('.board-field'), close);
    return {
        show(name) {
            input.value = name;
            close();
        },
    };
}
