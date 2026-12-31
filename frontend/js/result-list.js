// The list of reached stations (#252) in the journey column, opened from the station count in the top bar. Sorting
// and filtering are in result-list-rules.js; picking a station opens its connection as a click on its dot does.
import { listedStations, namelessFor, SORT_ORDERS } from './result-list-rules.js';
import { isColumnShown, isListShown, showStationList } from './station-details.js';
import {
    changesText, countryBadgeHtml, durationText, escapeHtml, transferLevel, untimedBadgeHtml
} from './util.js';
import { frequencyText } from './frequency.js';
import { t } from './i18n.js';
import { localStationName, stationName, stationNames } from './station-names.js';
import { nameReached, shownWithTimes } from './reachability.js';

// A search streams its stations in rounds; the list is redrawn at most this often meanwhile
const REFRESH_DEBOUNCE_MS = 300;
const FILTER_DEBOUNCE_MS = 150;
// Full data reaches tens of thousands of stations: rows are drawn a page at a time, more on request
const ROWS_PER_PAGE = 200;

const countButton = document.getElementById('resultsSection');
const list = document.getElementById('resultList');
const filterInput = document.getElementById('resultFilter');
const sortGroup = list.querySelector('.result-sort');
const sortButtons = sortGroup.querySelectorAll('[data-sort]');
const countLine = document.getElementById('resultListCount');
const rows = document.getElementById('resultListRows');
const moreButton = document.getElementById('resultListMore');

// The search's live results by stop id, owned by reachability
let stations = new Map();
// Results changed while the list was hidden: sorting tens of thousands of stations waits until it shows
let stale = false;
let sort = SORT_ORDERS.time;
let shownRows = ROWS_PER_PAGE;
// The stations the rows are drawn from, in their order: "show more" appends the next of them
let listed = [];
// The names the rows were written with; they can load after a search
let listedNames = null;
let refreshTimer = null;
// Without a map the list is the only view of the results, so each search's opens by itself (#420)
let opensByItself = false;
// Counts the renders, so that one that waited for names gives way to a later one
let renders = 0;

/** pickStation(stopId) opens the station's connection. */
export function initResultList(pickStation) {
    countButton.addEventListener('click', showStationList);
    let filterTimer;
    filterInput.addEventListener('input', () => {
        clearTimeout(filterTimer);
        filterTimer = setTimeout(renderFromTop, FILTER_DEBOUNCE_MS);
    });
    // Clears the filter first; stopPropagation keeps Escape from also closing the column
    filterInput.addEventListener('keydown', e => {
        if (e.key !== 'Escape' || !filterInput.value) return;
        e.stopPropagation();
        filterInput.value = '';
        renderFromTop();
    });
    sortButtons.forEach(button => button.addEventListener('click', () => {
        sort = button.dataset.sort;
        sortButtons.forEach(other => other.setAttribute('aria-pressed', String(other === button)));
        renderFromTop();
    }));
    rows.addEventListener('click', e => {
        const row = e.target.closest('.result-row');
        if (row) pickStation(row.dataset.id);
    });
    moreButton.addEventListener('click', showMore);
}

/**
 * For while there is no map: the list opens with each search's first stations, and at once with those reached, unless
 * the column shows something already.
 */
export function openListByItself(on) {
    opensByItself = on;
    if (on && stations.size > 0 && !isColumnShown()) showStationList();
}

/** Takes the shown query's stations by stop id; the count opens the list only when there are any. */
export function refreshResultList(reached) {
    // The count is disabled until a search reaches its first stations
    const first = countButton.disabled && reached.size > 0;
    stations = reached;
    countButton.disabled = reached.size === 0;
    // The bar shows the count and the list icon; a screen reader hears what the button does
    if (reached.size === 0) {
        countButton.removeAttribute('aria-label');
        shownRows = ROWS_PER_PAGE;
        // A hidden list would keep the last search's stations until it opens again
        listed = [];
        rows.innerHTML = '';
        renders++;
    } else {
        countButton.setAttribute('aria-label', t('resultList.open', { count: reached.size }));
    }
    if (!isListShown()) {
        stale = true;
        if (first && opensByItself) showStationList();
        return;
    }
    if (refreshTimer) return;
    refreshTimer = setTimeout(() => {
        refreshTimer = null;
        render();
    }, REFRESH_DEBOUNCE_MS);
}

/** Writes the rows again with the names known now: at once if the list is shown, else when it next shows. */
export function redrawResultList() {
    stale = true;
    if (isListShown()) render();
}

/** Brings the list up to date before it shows, if results changed while it was hidden. */
export function renderIfStale() {
    if (stale) render();
}

function renderFromTop() {
    shownRows = ROWS_PER_PAGE;
    render();
    list.scrollTop = 0;
}

/** The network reach has no journey times to sort by (#281). */
function order() {
    return shownWithTimes() ? sort : SORT_ORDERS.changes;
}

function nameless() {
    return namelessFor(stations.values(), order(), filterInput.value, shownRows);
}

/** At once, or once the names of its rows are there: stations that came by number have none yet (#481). */
async function render() {
    const turn = ++renders;
    stale = false;
    const missing = nameless();
    if (missing.length > 0) {
        if (rows.childElementCount === 0) countLine.textContent = t('resultList.loadingNames');
        await nameReached(missing);
        // A later render has taken over, or the names did not come and the stations are about to be replaced
        if (turn !== renders || nameless().length > 0) return;
    }
    sortGroup.hidden = !shownWithTimes();
    listedNames = stationNames();
    listed = listedStations(stations.values(), order(), filterInput.value);
    const filtered = filterInput.value.trim() !== '';
    countLine.textContent = filtered
        ? t('resultList.matching', { count: listed.length, total: stations.size }) : '';
    rows.innerHTML = listed.length === 0 && stations.size > 0
        ? `<div class="no-results">${escapeHtml(t('resultList.noMatch'))}</div>`
        : rowsHtml(0);
    renderMoreButton();
}

// Appends the next page: writing all rows again would cost more with every page
function showMore() {
    const from = shownRows;
    shownRows += ROWS_PER_PAGE;
    // With a redraw due, other names or names still to load, the rows and their order are out of date
    if (refreshTimer || listedNames !== stationNames() || nameless().length > 0) {
        render();
        return;
    }
    rows.insertAdjacentHTML('beforeend', rowsHtml(from));
    renderMoreButton();
}

function rowsHtml(from) {
    return listed.slice(from, shownRows).map(rowHtml).join('');
}

function renderMoreButton() {
    const left = listed.length - shownRows;
    moreButton.hidden = left <= 0;
    if (left > 0) moreButton.textContent = t('resultList.showMore', { count: Math.min(left, ROWS_PER_PAGE) });
}

/** The station's dot as on the map: a ring for a station reached only with estimated timetables (#259). */
function dotHtml(station, level) {
    if (station.estimatedOnly !== true) return `<span class="result-dot level-${level}"></span>`;
    const label = escapeHtml(t('journey.estimatedOnly'));
    return `<span class="result-dot level-${level} is-estimated" title="${label}" aria-label="${label}"`
        + ' role="img"></span>';
}

function rowHtml(station) {
    const level = transferLevel(station.transfers);
    const local = localStationName(station.stopId, station.stopName);
    const often = frequencyText(station);
    return `<button type="button" class="result-row" data-id="${escapeHtml(station.stopId)}">`
        + dotHtml(station, level)
        + '<span class="result-station">'
        + `<span class="result-name">${escapeHtml(stationName(station.stopId, station.stopName))}</span>`
        + countryBadgeHtml(station.country)
        + untimedBadgeHtml(station.untimed)
        + (local === null ? '' : `<span class="journey-local-name">${escapeHtml(local)}</span>`)
        + (often ? `<span class="result-often">${escapeHtml(often)}</span>` : '')
        + '</span>'
        + '<span class="result-side">'
        + `<span class="result-duration">${escapeHtml(durationText(station.totalDurationMinutes))}</span>`
        + `<span class="result-changes">${escapeHtml(changesText(station.transfers))}</span>`
        + '</span></button>';
}
