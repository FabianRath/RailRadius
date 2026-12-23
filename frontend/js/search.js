import { searchStations } from './api.js';
import { countryBadgeHtml, escapeHtml } from './util.js';
import { icon } from './icons.js';
import { isUpdatingTimetables } from './server-status.js';
import { t } from './i18n.js';
import { pickExampleStation } from './home-country.js';
import { stationName } from './station-names.js';
import { readQuery } from './query-form.js';
import { requestModeOf } from './query.js';
import { bestMatch, clickSelectsAll, namesChosenStation, nextMarked } from './search-rules.js';

const SEARCH_DEBOUNCE_MS = 300;
const MIN_QUERY_LENGTH = 2;

const searchInput = document.getElementById('searchInput');
const searchCountry = document.getElementById('searchCountry');
const stationResults = document.getElementById('stationResults');
const searchCell = searchInput.closest('.board-from');
// The shown results by id, so a click hands on the whole station, coordinates included
const stationsById = new Map();
// The chosen station's name as the field shows it; while the field holds another text, no station is picked for it
let chosenName = null;
let debounceTimer;
// Counts the searches, so an answer that arrives after a newer search or a pick is dropped
let latestSearch = 0;

/** onSelect receives the picked station as the search returns it (id, name, latitude, longitude, …). */
export function initSearch(onSelect) {
    searchInput.addEventListener('input', () => {
        searchCountry.textContent = '';
        searchInput.title = '';
        markItem(-1);
        clearTimeout(debounceTimer);
        debounceTimer = setTimeout(() => runSearch(searchInput.value), SEARCH_DEBOUNCE_MS);
    });
    // Selected on focus, so typing replaces the chosen station; the mouseup of the focusing click would clear it again
    searchInput.addEventListener('focus', () => {
        searchInput.select();
        searchInput.addEventListener('mouseup', e => e.preventDefault(), { once: true });
    });
    searchInput.addEventListener('mousedown', e => {
        if (!clickSelectsAll(document.activeElement === searchInput, searchInput.value, chosenName)) return;
        e.preventDefault();
        searchInput.select();
    });
    stationResults.addEventListener('click', e => {
        const item = e.target.closest('.station-item');
        if (item) pickItem(item, onSelect);
    });
    // The list covers the map, so it closes like a dropdown; stopPropagation keeps Escape from also closing the journey
    searchInput.addEventListener('keydown', e => {
        // While an input method composes a word (Japanese), its keys are not for the list
        if (e.isComposing) return;
        if (e.key === 'Escape') {
            e.stopPropagation();
            closeResults();
        } else if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
            const items = resultItems();
            if (items.length === 0) return;
            e.preventDefault();
            markItem(nextMarked(items.indexOf(markedItem()), e.key === 'ArrowDown' ? 1 : -1, items.length));
        } else if (e.key === 'Enter') {
            settleStation(onSelect);
        }
    });
    document.addEventListener('click', e => {
        if (!searchCell.contains(e.target)) closeResults();
    });
}

/**
 * Makes the chosen station the one the field names: picks the marked result, else the best match of a typed text.
 * Answers whether the field names a station; if not, the list says why, or an unsearchable text gets the focus.
 */
export async function settleStation(onSelect) {
    const marked = markedItem();
    if (marked) {
        pickItem(marked, onSelect);
        return true;
    }
    const text = searchInput.value;
    if (namesChosenStation(text, chosenName)) return true;
    clearTimeout(debounceTimer);
    const station = bestMatch(await runSearch(text), text, searchInput.value);
    if (station) {
        closeResults();
        setStation(station, onSelect);
    } else if (text.length < MIN_QUERY_LENGTH) {
        searchInput.focus();
    }
    return station !== null;
}

function pickItem(item, onSelect) {
    const station = stationsById.get(item.dataset.id);
    closeResults();
    if (station) setStation(station, onSelect);
}

function closeResults() {
    showResults('');
}

function showResults(html) {
    stationResults.innerHTML = html;
    searchInput.setAttribute('aria-expanded', String(resultItems().length > 0));
    searchInput.removeAttribute('aria-activedescendant');
}

function resultItems() {
    return [...stationResults.querySelectorAll('.station-item')];
}

function markedItem() {
    return stationResults.querySelector('.station-item[aria-selected="true"]');
}

/** Marks the result at the index for Enter, -1 for none. */
function markItem(index) {
    const items = resultItems();
    items.forEach((item, i) => item.setAttribute('aria-selected', String(i === index)));
    searchInput.removeAttribute('aria-activedescendant');
    if (!items[index]) return;
    items[index].scrollIntoView({ block: 'nearest' });
    searchInput.setAttribute('aria-activedescendant', items[index].id);
}

/** Selects the example's station (`exampleStation`), unless the user has started typing meanwhile. */
export async function prefillStation(example, onSelect) {
    try {
        const station = pickExampleStation(await searchStations(example.name), example);
        if (!station || isStationTyped()) return;
        setStation(station, onSelect);
    } catch (error) {
        console.error('Example station lookup failed:', error);
    }
}

/** Whether the field holds a text; asked before the page fills in a station, which must not replace a typed one. */
export function isStationTyped() {
    return searchInput.value !== '';
}

/** Shows the station in the search field and selects it, as if it had been picked from the results. */
export function setStation(station, onSelect) {
    clearTimeout(debounceTimer);
    latestSearch++;
    const name = stationName(station.id, station.name);
    searchInput.value = name;
    // Read back, as the field may hold it changed (no line breaks)
    chosenName = searchInput.value;
    // The field fits 99 % of the names; the rest are cut off with an ellipsis
    searchInput.title = name;
    searchCountry.textContent = station.country ?? '';
    // A station filled in while the field has focus (the example, on a first visit) is replaced by typing too
    if (document.activeElement === searchInput) searchInput.select();
    onSelect(station);
}

/** Lists the stations matching the text and answers them, best first; null if that failed or came too late. */
async function runSearch(query) {
    const search = ++latestSearch;
    if (!query || query.length < MIN_QUERY_LENGTH) {
        closeResults();
        return [];
    }
    try {
        const stations = await searchStations(query, requestModeOf(readQuery()));
        // During a reload the index is empty; the notice explains that better than "No stations found"
        const updating = stations.length === 0 && await isUpdatingTimetables();
        if (search !== latestSearch) return null;
        stationsById.clear();
        stations.forEach(s => stationsById.set(s.id, s));
        if (updating) {
            closeResults();
        } else {
            showResults(stations.length === 0
                ? `<div class="no-results">${escapeHtml(t('search.noResults'))}</div>`
                : '<div class="station-list" role="listbox" id="stationList"'
                    + ` aria-label="${escapeHtml(t('board.from'))}">`
                    + `${stations.map(stationItemHtml).join('')}</div>`);
        }
        return stations;
    } catch (error) {
        console.error('Search error:', error);
        const updating = await isUpdatingTimetables();
        if (search !== latestSearch) return null;
        showResults(updating
            ? '' : `<div class="no-results">${icon('triangle-alert')} ${escapeHtml(t('search.failed'))}</div>`);
        return null;
    }
}

function stationItemHtml(station, index) {
    const detail = t('search.connections', { count: station.connections });
    const name = stationName(station.id, station.name);
    return `<div class="station-item" role="option" id="station-${index}" aria-selected="false"`
        + ` data-id="${escapeHtml(station.id)}" data-name="${escapeHtml(name)}">`
        + `<div class="station-name">${escapeHtml(name)}${countryBadgeHtml(station.country)}</div>`
        + `<div class="station-id">${escapeHtml(detail)}</div>`
        + '</div>';
}
