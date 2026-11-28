// Stations tab of the admin panel: what the last load from the zips fixed through station-overrides.txt and which
// stops the rules flagged as likely wrong (#115). A flagged stop is fixed by a line in that file and a reload.
// Clicking a flagged stop closes the panel and shows where it lies on the map.
import { fetchStationSanity } from './api.js';
import { showPlace } from './map.js';
import { escapeHtml } from './util.js';

const COORDINATE_DIGITS = 5;
const OVERRIDE_RESULTS = {
    hide: () => 'hidden',
    checked: () => 'checked, left as it is',
    merge: override => `merged into ${override.mergedInto}`,
};

const refreshButton = document.getElementById('sanityRefresh');
const summary = document.getElementById('sanitySummary');
const overrideRows = document.getElementById('sanityOverrideRows');
const flagRows = document.getElementById('sanityFlagRows');

let flagged = [];

export function initStationSanity() {
    refreshButton.addEventListener('click', refreshStationSanity);
    flagRows.addEventListener('click', event => {
        const button = event.target.closest('[data-flag]');
        if (button) showFlag(flagged[Number(button.dataset.flag)]);
    });
}

export async function refreshStationSanity() {
    try {
        render(await fetchStationSanity());
    } catch (e) {
        showSummary(`Station sanity failed: ${e.message}`, true);
    }
}

function render(report) {
    overrideRows.innerHTML = report.overrides.map(overrideRowHtml).join('');
    flagged = report.flagged;
    flagRows.innerHTML = flagged.map(flagRowHtml).join('');
    showSummary(overview(report), report.unusedOverrides.length > 0);
}

function overview(report) {
    if (!report.loadedAt) return 'No load from the zips has been checked yet. Rebuild from zips (Tools) to check.';
    const unused = report.unusedOverrides.length === 0 ? ''
        : ` Matched no stop, so fix or remove: ${report.unusedOverrides.join(', ')}.`;
    return `Checked at the load of ${report.loadedAt}: ${report.overrides.length} override(s) applied, `
        + `${report.flagged.length} stop(s) flagged.${unused}`;
}

function overrideRowHtml(override) {
    const now = override.action === 'move' ? position(override.latitude, override.longitude)
        : `<span class="feed-muted">${escapeHtml(OVERRIDE_RESULTS[override.action](override))}</span>`;
    return `<tr><td>${escapeHtml(override.stopId)}</td><td>${escapeHtml(override.name ?? '')}</td>`
        + `<td>${escapeHtml(override.action)}</td>`
        + `<td>${position(override.feedLatitude, override.feedLongitude)}</td><td>${now}</td></tr>`;
}

function flagRowHtml(flag, index) {
    return `<tr><td>${escapeHtml(flag.rule)}</td>`
        + `<td><button type="button" class="sanity-place" data-flag="${index}" title="Show on the map">`
        + `${escapeHtml(flag.stopId)}</button></td>`
        + `<td>${escapeHtml(flag.name ?? '')}${stationNote(flag)}</td>`
        + `<td>${position(flag.latitude, flag.longitude)}</td>`
        + `<td class="feed-wrap">${escapeHtml(flag.evidence)}</td></tr>`;
}

// The served station's name and ID when the stop was merged into another one, as search and the map show it
function stationNote(flag) {
    if (!flag.stationId || flag.stationId === flag.stopId) return '';
    return `<div class="feed-muted">in ${escapeHtml(flag.stationName ?? '')} (${escapeHtml(flag.stationId)})</div>`;
}

function showFlag(flag) {
    flagRows.closest('dialog').close();
    showPlace(flag.latitude, flag.longitude,
        `<div class="popup-station">${escapeHtml(flag.name ?? flag.stopId)}</div>`
        + `<div class="popup-meta popup-mono">${escapeHtml(flag.stopId)}<br>`
        + `${position(flag.latitude, flag.longitude)}</div>`
        + (flag.stationId && flag.stationId !== flag.stopId
            ? `<div class="popup-meta">Shown as ${escapeHtml(flag.stationName ?? '')} `
                + `<span class="popup-mono">${escapeHtml(flag.stationId)}</span></div>` : '')
        + `<div class="popup-meta">${escapeHtml(flag.rule)}: ${escapeHtml(flag.evidence)}</div>`);
}

function position(lat, lon) {
    return `${lat.toFixed(COORDINATE_DIGITS)}, ${lon.toFixed(COORDINATE_DIGITS)}`;
}

function showSummary(text, isError) {
    summary.textContent = text;
    summary.classList.toggle('is-error', isError);
}
