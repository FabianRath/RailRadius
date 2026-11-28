// Stations tab of the admin panel: what the last load from the zips fixed through station-overrides.txt and which
// stops the rules flagged as likely wrong (#115). A flagged stop is fixed by a line in that file and a reload.
import { fetchStationSanity } from './api.js';
import { escapeHtml } from './util.js';

const COORDINATE_DIGITS = 5;

const refreshButton = document.getElementById('sanityRefresh');
const summary = document.getElementById('sanitySummary');
const overrideRows = document.getElementById('sanityOverrideRows');
const flagRows = document.getElementById('sanityFlagRows');

export function initStationSanity() {
    refreshButton.addEventListener('click', refreshStationSanity);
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
    flagRows.innerHTML = report.flagged.map(flagRowHtml).join('');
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
    const now = override.action === 'hide' ? '<span class="feed-muted">hidden</span>'
        : position(override.latitude, override.longitude);
    return `<tr><td>${escapeHtml(override.stopId)}</td><td>${escapeHtml(override.name ?? '')}</td>`
        + `<td>${escapeHtml(override.action)}</td>`
        + `<td>${position(override.feedLatitude, override.feedLongitude)}</td><td>${now}</td></tr>`;
}

function flagRowHtml(flag) {
    return `<tr><td>${escapeHtml(flag.rule)}</td><td>${escapeHtml(flag.stopId)}</td>`
        + `<td>${escapeHtml(flag.name ?? '')}</td><td>${position(flag.latitude, flag.longitude)}</td>`
        + `<td class="feed-wrap">${escapeHtml(flag.evidence)}</td></tr>`;
}

function position(lat, lon) {
    return `${lat.toFixed(COORDINATE_DIGITS)}, ${lon.toFixed(COORDINATE_DIGITS)}`;
}

function showSummary(text, isError) {
    summary.textContent = text;
    summary.classList.toggle('is-error', isError);
}
