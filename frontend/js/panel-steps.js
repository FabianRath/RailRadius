// What Back does in the journey panel on phones (#404), DOM-free. There the list of stations, a station's card and its
// journey's page lie over the map, so each is a step with a history entry of its own: { view, depth }, depth being the
// number of steps from the map. panel-history.js keeps the entries.
export const VIEWS = { list: 'list', card: 'card', journey: 'journey' };

/**
 * How the history follows the panel to `view`, null for the map alone, from the entry `at`, null for the map's:
 * { go }, { push } or { replace }, or null where it stays.
 */
export function stepTo(view, at) {
    const depth = at?.depth ?? 0;
    if (view === null) return depth > 0 ? { go: -depth } : null;
    // Another station's card takes the place of the last one's
    if (at?.view === view) return null;
    if (view === VIEWS.card && at?.view === VIEWS.journey) return { go: -1 };
    if (view === VIEWS.list && at?.view === VIEWS.card) {
        // A card further from the map than one step was opened from the list
        return depth > 1 ? { go: -1 } : { replace: { view, depth } };
    }
    return { push: { view, depth: depth + 1 } };
}

/** What the panel shows after Back or Forward from one entry to another, null for the map alone. */
export function viewAfter(from, to) {
    // Under a journey lies its card, also where the entry doesn't know it: one the pages' tabs have added
    if (!to && from?.view === VIEWS.journey && from.depth === 1) return VIEWS.card;
    return to?.view ?? null;
}
