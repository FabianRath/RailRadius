// On phones the search form folds into one line once a search has reached stations (#468): the line names the search
// that ran, beside the station count, and a tap on it opens the form. The rules are in search-fold-rules.js.
import { formAfter, OPEN_FORM, searchDetails } from './search-fold-rules.js';
import { stationName } from './station-names.js';
import { t } from './i18n.js';

const bar = document.querySelector('.page[data-page="search"] .board-bar');
const summary = document.getElementById('searchSummary');
const summaryName = document.getElementById('searchSummaryName');
const summaryDetails = document.getElementById('searchSummaryDetails');

let form = OPEN_FORM;

export function initSearchFold() {
    summary.addEventListener('click', () => {
        openSearchForm();
        // Not a field, which would bring up the phone's keyboard unasked; the next Tab reaches the first one
        bar.focus();
    });
    bar.tabIndex = -1;
    ['pointerdown', 'focusin'].forEach(type => bar.addEventListener(type, () => apply('work')));
}

/** A search from the station ({ id, name }) starts: the form is open until it reaches stations. */
export function awaitStations(station, query) {
    const name = stationName(station.id, station.name);
    const details = searchDetails(query);
    summaryName.textContent = name;
    summaryDetails.textContent = details;
    summary.setAttribute('aria-label', t('searchFold.edit', { search: `${name}, ${details}` }));
    apply('search');
}

/** The awaited search has this many stations so far. */
export function foldForStations(count) {
    if (count > 0) apply('stations');
}

export function openSearchForm() {
    apply('open');
}

function apply(event) {
    const wasFolded = form.folded;
    form = formAfter(form, event);
    if (form.folded === wasFolded) return;
    const focusInForm = bar.contains(document.activeElement);
    bar.classList.toggle('is-folded', form.folded);
    // Folding hides what had the focus, such as Go; where the line doesn't show, this does nothing
    if (form.folded && focusInForm) summary.focus();
}
