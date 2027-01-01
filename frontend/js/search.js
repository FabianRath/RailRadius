import { fetchStation, searchStations } from './api.js';
import { escapeHtml, selectForMouse } from './util.js';
import { icon } from './icons.js';
import { isUpdatingTimetables } from './server-status.js';
import { t } from './i18n.js';
import { pickExampleStation } from './home-country.js';
import { stationName, untimedStationNamesSettled } from './station-names.js';
import { readQuery } from './query-form.js';
import { requestModeOf } from './query.js';
import { bestMatch, isSearchable, suggestions } from './search-rules.js';
import {
    chosenOption, closeOnOutsideClick, listboxHtml, markedOption, markOption, onComboboxKey, optionHtml, showList
} from './combobox.js';
import { openSearchForm } from './search-fold.js';
import { carry } from './station-carry.js';
import { mainStation, startStations } from './city-rules.js';

const SEARCH_DEBOUNCE_MS = 300;

const searchInput = document.getElementById('searchInput');
const searchCountry = document.getElementById('searchCountry');
const stationResults = document.getElementById('stationResults');
const searchCell = searchInput.closest('.board-from');
// The shown results by id, so a click hands on the whole station, coordinates included
const stationsById = new Map();
// The chosen station and its name as the field shows it ({ station, name }); while the field holds another text, no
// station is picked for it
let chosen = null;
// Whether the page selected the focused field's text itself, as on a first visit: the next click then keeps it selected
let keepsSelection = false;
let debounceTimer;
// Counts the searches, so an answer that arrives after a newer search or a pick is dropped
let latestSearch = 0;

export function initSearch() {
    searchInput.addEventListener('input', () => {
        labelField();
        keepsSelection = false;
        markOption(searchInput, stationResults, -1);
        clearTimeout(debounceTimer);
        debounceTimer = setTimeout(() => runSearch(searchInput.value), SEARCH_DEBOUNCE_MS);
    });
    // Selected on focus, so typing replaces the chosen station
    searchInput.addEventListener('focus', () => selectForMouse(searchInput));
    searchInput.addEventListener('mousedown', e => {
        if (keepsSelection && document.activeElement === searchInput) {
            e.preventDefault();
            selectForMouse(searchInput);
        }
        keepsSelection = false;
    });
    stationResults.addEventListener('click', e => {
        const item = e.target.closest('.station-item');
        if (item) pickItem(item);
    });
    // The list covers the map, so it closes like a dropdown; Escape stops there, so it doesn't close the journey too
    searchInput.addEventListener('keydown', e => onComboboxKey(e, searchInput, stationResults,
        { close: closeResults, enter: () => settleStation(true) }));
    closeOnOutsideClick(searchCell, closeResults);
}

/**
 * Makes the chosen station the one the field names: picks the result the visitor marked, else the best match of a
 * typed text. With `takesOffer`, for Enter, the list's first result will do, which the page marks: the field then shows
 * its name before anything is searched, unlike with Go. Answers that station, as the search returns it (id, name,
 * latitude, longitude, …), or null if the field names none: then the list asks for the choice or says why there is
 * none, or an unsearchable text gets the focus.
 */
export async function settleStation(takesOffer = false) {
    const marked = takesOffer ? markedOption(stationResults) : chosenOption(stationResults);
    if (marked) {
        pickItem(marked);
        return chosen?.station ?? null;
    }
    const text = searchInput.value;
    if (text === chosen?.name) {
        dropSearch();
        closeResults();
        return chosen.station;
    }
    clearTimeout(debounceTimer);
    const stations = await runSearch(text);
    const offered = takesOffer && searchInput.value === text ? stations?.[0] : null;
    const station = bestMatch(stations, text, searchInput.value) ?? offered ?? null;
    if (station) {
        closeResults();
        chooseStation(station);
    } else if (!isSearchable(text)) {
        searchInput.focus();
    } else if (stations?.length > 0 && searchInput.value === text) {
        askToPick();
    }
    return station;
}

/** Says above the list that it waits for a choice: it was open before Go or Enter, so nothing else would change. */
function askToPick() {
    stationResults.insertAdjacentHTML('afterbegin',
        `<div class="no-results" role="status">${escapeHtml(t('board.pickStationFirst'))}</div>`);
}

/** Shows the chosen station's country and full name beside its name, and neither beside another text. */
function labelField() {
    const isNamed = searchInput.value === chosen?.name;
    searchCountry.textContent = isNamed ? chosen.station.country ?? '' : '';
    searchInput.title = isNamed ? titleOf(chosen) : '';
}

/** The full name, as the field cuts off 1 % of them; of a city the stations a search starts at. */
function titleOf({ station, name }) {
    if (!station.cityStations) return name;
    const names = startStations(station).map(({ id, name: ownName }) => stationName(id, ownName));
    return t('search.startsAt', { stations: names.join(', ') });
}

/** Forgets the search that waits or runs, so its answer doesn't open the list. */
function dropSearch() {
    clearTimeout(debounceTimer);
    latestSearch++;
}

function pickItem(item) {
    const station = stationsById.get(item.dataset.id);
    closeResults();
    if (station) chooseStation(station);
}

/** A station the visitor picked or typed, which comes along to the other pages (#467). */
function chooseStation(station) {
    setStation(station);
    carry.chose('search', station.id, mainStation(station).id);
}

function closeResults() {
    showResults('');
}

function showResults(html) {
    showList(searchInput, stationResults, html);
}

/** Selects the example's station (`exampleStation`), unless the user has started typing meanwhile. */
export async function prefillStation(example) {
    try {
        const station = pickExampleStation(await searchStations(example.name), example);
        if (!station || isStationTyped()) return;
        setStation(station);
    } catch (error) {
        console.error('Example station lookup failed:', error);
    }
}

/**
 * Fills in a station that came along from another page (#467), ready for Go, unless the visitor types meanwhile.
 * Answers it, or null if the server doesn't know it.
 */
export async function fillStation(stationId) {
    const before = searchInput.value;
    try {
        const station = await fetchStation(stationId);
        if (searchInput.value === before) setStation(station);
        return station;
    } catch (error) {
        console.warn('The station from the other page is not filled in:', error);
        return null;
    }
}

/** Whether the field holds a text; asked before the page fills in a station, which must not replace a typed one. */
export function isStationTyped() {
    return searchInput.value !== '';
}

/**
 * Shows the station in the search field and selects it, as if it had been picked from the results; a folded form
 * opens (#468), as the station is there to be searched.
 */
export function setStation(station) {
    openSearchForm();
    dropSearch();
    searchInput.value = stationName(station.id, station.name);
    // Read back, as the field may hold it changed (no line breaks)
    chosen = { station, name: searchInput.value };
    labelField();
    // A station filled in while the field has focus (the example, on a first visit) is replaced by typing too
    if (document.activeElement === searchInput) {
        searchInput.select();
        keepsSelection = true;
    }
}

/** Lists the stations matching the text and answers them as listed; null if that failed or came too late. */
async function runSearch(query) {
    const search = ++latestSearch;
    if (!isSearchable(query)) {
        closeResults();
        return [];
    }
    try {
        // The network reach's matches are written with their names, which may still be loading
        const [found] = await Promise.all([
            searchStations(query, requestModeOf(readQuery())), untimedStationNamesSettled()]);
        const stations = suggestions(found, query);
        // During a reload the index is empty; the notice explains that better than "No stations found"
        const updating = stations.length === 0 && await isUpdatingTimetables();
        if (search !== latestSearch) return null;
        // Marked by the visitor on the list of an earlier text while this answer was on its way
        const chosenId = chosenOption(stationResults)?.dataset.id;
        stationsById.clear();
        stations.forEach(s => stationsById.set(s.id, s));
        if (updating) {
            closeResults();
        } else {
            showResults(stations.length === 0
                ? `<div class="no-results">${escapeHtml(t('search.noResults'))}</div>`
                : listboxHtml('stationList', t('board.from'), stations.map(stationOptionHtml)));
            const kept = stations.findIndex(station => station.id === chosenId);
            markOption(searchInput, stationResults, Math.max(kept, 0), kept < 0);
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

function stationOptionHtml(station, index) {
    const name = stationName(station.id, station.name);
    return optionHtml({
        id: `station-${index}`, name, country: station.country,
        detail: station.cityStations ? t('search.wholeCity', { count: station.cityStations.length })
            : t('search.connections', { count: station.connections }),
        data: { id: station.id, name },
    });
}
