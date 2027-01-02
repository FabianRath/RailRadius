// The history entries of the journey panel's views on phones (#404), by the rules of panel-steps.js. The panel changes
// at once and the history follows, so what Back or Forward shows is mostly there already.
import { restorePageAddress } from './page-address.js';
import { pageOf } from './pages.js';
import { stepTo, viewAfter } from './panel-steps.js';

// Wider, the panel lies beside the map, and Back has nothing to lead to
const overMap = matchMedia('(width < 768px)');

// The entry the search page was at last
let at = null;

/** show(view) shows the view gone to with Back or Forward, null for the map alone. */
export function initPanelHistory(show) {
    // A reload keeps the entry but not the panel
    if (entryNow()) history.replaceState(null, '');
    window.addEventListener('popstate', () => {
        if (!isSearchShown()) return;
        const from = at;
        at = entryNow();
        if (!from && !at) return;
        // A search may have run since the entry was left
        restorePageAddress();
        show(viewAfter(from, at));
    });
}

/** Has the history follow the panel, which shows this view now, null for none. */
export function followPanel(view) {
    if (!isSearchShown()) return;
    const step = stepTo(view, entryNow());
    if (step?.go) {
        history.go(step.go);
        return;
    }
    if (step?.replace) history.replaceState({ panel: step.replace }, '');
    if (step?.push && overMap.matches) history.pushState({ panel: step.push }, '');
    at = entryNow();
}

function entryNow() {
    return history.state?.panel ?? null;
}

/** A journey can arrive after the visitor has gone to another page, whose entry it must not touch. */
function isSearchShown() {
    return pageOf(location.pathname) === 'search';
}
