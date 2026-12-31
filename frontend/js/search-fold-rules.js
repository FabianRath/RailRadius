// When the search form folds into one line on phones (#468), and what that line says. DOM-free; search-fold.js puts
// it on the page, and css/app.css folds only below 768px.
import { hasTimes } from './query.js';
import { changesText, fmtMins } from './util.js';

/** The form at a page load: open, with no search waited for. */
export const OPEN_FORM = Object.freeze({ folded: false, awaited: false });

/**
 * The form's state ({ folded, awaited }) after an event: 'search' one starts, and its first stations are awaited;
 * 'stations' it has reached some, which folds the form, once per search; 'work' the visitor is in the form again, so
 * it stays open; 'open' the form opens, by a tap, a new station, or a search that fails or reaches nothing.
 */
export function formAfter(state, event) {
    if (event === 'search') return { folded: false, awaited: true };
    if (event === 'stations') return state.awaited ? { folded: true, awaited: false } : state;
    if (event === 'work') return { ...state, awaited: false };
    return OPEN_FORM;
}

/** What follows the station's name in the line: the changes and, if the search had one, its journey limit. */
export function searchDetails(query) {
    const parts = [changesText(query.maxTransfers)];
    // The network reach ignores the limit (#281), so its line names none
    if (hasTimes(query) && query.maxJourneyHours != null) {
        parts.push(fmtMins(Math.round(query.maxJourneyHours * 60)));
    }
    return parts.join(' · ');
}
