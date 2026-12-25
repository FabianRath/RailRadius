// Stations tab of the admin panel: what the last load from the zips fixed through station-overrides.txt and which
// stops the rules flagged as likely wrong (#115). A flagged stop is fixed by a line in that file and a reload.
// Clicking a flagged stop closes the panel and shows where it lies on the map. Below the overrides, the stops that
// not-rail.txt removed (#129). The ## headings of both files fold their rows into one row each, closed until clicked.
import { fetchStationSanity } from './api.js';
import { icon } from './icons.js';
import { showPlace } from './map.js';
import { folderSummary, groupByFolder } from './station-sanity-rules.js';
import { escapeHtml } from './util.js';

const COORDINATE_DIGITS = 5;
const OVERRIDE_RESULTS = {
    hide: () => 'hidden',
    checked: () => 'checked, left as it is',
    merge: override => `merged into ${override.mergedInto}`,
    english: () => 'English name corrected',
};

const refreshButton = document.getElementById('sanityRefresh');
const summary = document.getElementById('sanitySummary');
const overrideRows = document.getElementById('sanityOverrideRows');
const removedRows = document.getElementById('sanityRemovedRows');
const flagRows = document.getElementById('sanityFlagRows');
const OVERRIDE_COLUMNS = 5;
const REMOVED_COLUMNS = 4;

let flagged = [];
let renderOverrides;
let renderRemoved;

export function initStationSanity() {
    refreshButton.addEventListener('click', refreshStationSanity);
    renderOverrides = foldedTable(overrideRows, OVERRIDE_COLUMNS, overrideRowHtml, override => override.action);
    renderRemoved = foldedTable(removedRows, REMOVED_COLUMNS, removedRowHtml, ruleValue);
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
    renderOverrides(report.overrides);
    // A report saved before #129 has no removed stops
    renderRemoved(report.removed ?? []);
    flagged = report.flagged;
    flagRows.innerHTML = flagged.map(flagRowHtml).join('');
    showSummary(overview(report), report.unusedOverrides.length > 0);
}

function overview(report) {
    if (!report.loadedAt) return 'No load from the zips has been checked yet. Rebuild from zips (Tools) to check.';
    const unused = report.unusedOverrides.length === 0 ? ''
        : ` Matched no stop, so fix or remove: ${report.unusedOverrides.join(', ')}.`;
    const removed = report.removed?.length ?? 0;
    return `Checked at the load of ${report.loadedAt}: ${report.overrides.length} override(s) applied, `
        + `${removed} stop(s) removed as not rail, ${report.flagged.length} stop(s) flagged.${unused}`;
}

/**
 * Renders items into the table body: those without a group as rows, each group as a folder row that opens its rows,
 * summed up by keyOf. Returns the render function; folders stay open across renders by name.
 */
function foldedTable(tbody, columns, rowHtml, keyOf) {
    const openFolders = new Set();
    let folderNames = [];
    tbody.addEventListener('click', event => {
        const toggle = event.target.closest('[data-folder]');
        if (!toggle) return;
        const open = toggle.getAttribute('aria-expanded') !== 'true';
        const name = folderNames[Number(toggle.dataset.folder)];
        if (open) {
            openFolders.add(name);
        } else {
            openFolders.delete(name);
        }
        toggle.setAttribute('aria-expanded', String(open));
        for (const row of tbody.querySelectorAll(`[data-in-folder="${toggle.dataset.folder}"]`)) row.hidden = !open;
    });
    return items => {
        const { loose, folders } = groupByFolder(items);
        folderNames = folders.map(folder => folder.name);
        tbody.innerHTML = loose.map(item => `<tr>${rowHtml(item)}</tr>`).join('')
            + folders.map((folder, index) => {
                const open = openFolders.has(folder.name);
                return `<tr class="sanity-folder"><td class="feed-wrap" colspan="${columns}">`
                    + `<button type="button" class="sanity-folder-toggle" data-folder="${index}"`
                    + ` aria-expanded="${open}">${icon('chevron-right')}<span>${escapeHtml(folder.name)}</span>`
                    + `<span class="feed-muted">${escapeHtml(folderSummary(folder, keyOf))}</span></button></td></tr>`
                    + folder.items.map(item => `<tr data-in-folder="${index}"${open ? '' : ' hidden'}>`
                        + `${rowHtml(item)}</tr>`).join('');
            }).join('');
    };
}

function overrideRowHtml(override) {
    const now = override.action === 'move' ? position(override.latitude, override.longitude)
        : `<span class="feed-muted">${escapeHtml(OVERRIDE_RESULTS[override.action](override))}</span>`;
    return `<td>${escapeHtml(override.stopId)}</td><td>${escapeHtml(override.name ?? '')}</td>`
        + `<td>${escapeHtml(override.action)}</td>`
        + `<td>${position(override.feedLatitude, override.feedLongitude)}</td><td>${now}</td>`;
}

// "germany;agency;Weissenburg" -> "Weissenburg": the agency or stop prefix, as the folder sums its stops up
function ruleValue(removed) {
    return removed.rule.split(';').slice(2).join(';');
}

function removedRowHtml(removed) {
    return `<td>${escapeHtml(removed.stopId)}</td><td>${escapeHtml(removed.name ?? '')}</td>`
        + `<td>${position(removed.latitude, removed.longitude)}</td><td>${escapeHtml(removed.rule)}</td>`;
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
