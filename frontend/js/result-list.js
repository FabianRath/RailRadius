// The list of reached stations (#252) in the journey column, opened from the station count in the top bar. Sorting
// and filtering are in result-list-rules.js; picking a station opens its connection as a click on its dot does.
import { listedStations, SORT_ORDERS } from './result-list-rules.js';
import { showStationList } from './station-details.js';
import { changesText, countryBadgeHtml, escapeHtml, fmtMins } from './util.js';
import { MAX_TRANSFER_LEVEL } from './map.js';
import { t } from './i18n.js';
import { localStationName, stationName } from './station-names.js';

// A search streams its stations in rounds; the list is redrawn at most this often meanwhile
const REFRESH_DEBOUNCE_MS = 300;
const FILTER_DEBOUNCE_MS = 150;
// Full data reaches tens of thousands of stations: rows are drawn a page at a time, more on request
const ROWS_PER_PAGE = 200;

const countButton = document.getElementById('resultsSection');
const list = document.getElementById('resultList');
const filterInput = document.getElementById('resultFilter');
const sortButtons = list.querySelectorAll('[data-sort]');
const countLine = document.getElementById('resultListCount');
const rows = document.getElementById('resultListRows');
const moreButton = document.getElementById('resultListMore');

let stations = [];
let sort = SORT_ORDERS.time;
let shownRows = ROWS_PER_PAGE;
let refreshTimer = null;

/** pickStation(stopId) opens the station's connection. */
export function initResultList(pickStation) {
    countButton.addEventListener('click', () => {
        render();
        showStationList();
    });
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
    moreButton.addEventListener('click', () => {
        shownRows += ROWS_PER_PAGE;
        render();
    });
}

/** Takes the shown query's stations; the count opens the list only when there are any. */
export function refreshResultList(reached) {
    stations = reached;
    countButton.disabled = reached.length === 0;
    // The bar shows the count and the list icon; a screen reader hears what the button does
    if (reached.length === 0) countButton.removeAttribute('aria-label');
    else countButton.setAttribute('aria-label', t('resultList.open', { count: reached.length }));
    if (reached.length === 0) shownRows = ROWS_PER_PAGE;
    if (refreshTimer) return;
    refreshTimer = setTimeout(() => {
        refreshTimer = null;
        render();
    }, REFRESH_DEBOUNCE_MS);
}

function renderFromTop() {
    shownRows = ROWS_PER_PAGE;
    render();
    list.scrollTop = 0;
}

function render() {
    const listed = listedStations(stations, sort, filterInput.value);
    const filtered = filterInput.value.trim() !== '';
    countLine.textContent = filtered
        ? t('resultList.matching', { count: listed.length, total: stations.length }) : '';
    rows.innerHTML = listed.length === 0 && stations.length > 0
        ? `<div class="no-results">${escapeHtml(t('resultList.noMatch'))}</div>`
        : listed.slice(0, shownRows).map(rowHtml).join('');
    const left = listed.length - shownRows;
    moreButton.hidden = left <= 0;
    if (left > 0) moreButton.textContent = t('resultList.showMore', { count: Math.min(left, ROWS_PER_PAGE) });
}

function rowHtml(station) {
    const level = Math.min(station.transfers, MAX_TRANSFER_LEVEL);
    const local = localStationName(station.stopId, station.stopName);
    const duration = station.totalDurationMinutes == null ? '' : fmtMins(station.totalDurationMinutes);
    return `<button type="button" class="result-row" data-id="${escapeHtml(station.stopId)}">`
        + `<span class="result-dot level-${level}"></span>`
        + '<span class="result-station">'
        + `<span class="result-name">${escapeHtml(stationName(station.stopId, station.stopName))}</span>`
        + countryBadgeHtml(station.country)
        + (local === null ? '' : `<span class="journey-local-name">${escapeHtml(local)}</span>`)
        + '</span>'
        + '<span class="result-side">'
        + `<span class="result-duration">${escapeHtml(duration)}</span>`
        + `<span class="result-changes">${escapeHtml(changesText(station.transfers))}</span>`
        + '</span></button>';
}
