// Admin panel: buttons for the /api/admin endpoints, only reachable after the dev login. Each action shows the raw
// JSON response, so it replaces the matching `scripts/api.sh` command. The Feeds, Alerts and Stations tabs are
// their own views (feeds.js, feed-alerts.js, station-sanity.js).
import {
    clearDebugTrigger, deleteGtfsCache, fetchCacheStats, fetchGtfsLoadStatus, fetchGtfsStats, fetchUsage,
    reloadGtfs, setDebugTrigger,
} from './api.js';
import { initDebugOverlay, startDebugPolling, stopDebugPolling } from './debug.js';
import { initFeeds, refreshFeedStorage, refreshFeeds } from './feeds.js';
import { initFeedAlerts, refreshFeedAlerts } from './feed-alerts.js';
import { initStationSanity, refreshStationSanity } from './station-sanity.js';
import { initNetworkGraph, showNetworkGraph } from './network-graph.js';
import { initNetworkLandscape, showNetworkLandscape } from './network-landscape.js';
import { closeOnBackdropClick, fmtSeconds, selectTab } from './util.js';

const JSON_INDENT = 2;
const PROGRESS_POLL_INTERVAL_MS = 1000;
const PHASE_LABELS = {
    IDLE: 'Idle', PARSING: 'Parsing feeds', MERGING: 'Merging stations', SAVING: 'Writing cache',
    DONE: 'Done', FAILED: 'Failed',
};

// Keys match the data-action attributes in index.html
const ACTIONS = {
    gtfsStats: { run: fetchGtfsStats },
    cacheStats: { run: fetchCacheStats },
    usage: { run: fetchUsage },
    debugOn: { run: setDebugTrigger },
    debugOff: { run: clearDebugTrigger },
    reloadGtfs: {
        run: reloadGtfs,
        showsProgress: true,
        confirm: 'Reparse all GTFS zips and rewrite the cache? This takes minutes on the full dataset, '
            + 'and searches fail until it is done.',
    },
    deleteGtfsCache: {
        run: deleteGtfsCache,
        confirm: 'Delete the GTFS cache file? The next start has to reparse all zips.',
    },
};

const openButton = document.getElementById('adminOpen');
const dialog = document.getElementById('adminPanel');
const actionButtons = dialog.querySelectorAll('[data-action]');
const tabs = dialog.querySelectorAll('[data-tab]');
const views = dialog.querySelectorAll('[data-view]');
const networkButtons = dialog.querySelectorAll('[data-network-view]');
const networkPanes = dialog.querySelectorAll('[data-network-pane]');
const output = document.getElementById('adminOutput');
const progress = document.getElementById('adminProgress');
const progressBar = document.getElementById('adminProgressBar');
const progressText = document.getElementById('adminProgressText');

let networkView = 'graph';

export function initAdminPanel() {
    openButton.addEventListener('click', () => {
        dialog.showModal();
        refreshFeedStorage();
    });
    document.getElementById('adminClose').addEventListener('click', () => dialog.close());
    closeOnBackdropClick(dialog);
    actionButtons.forEach(button => button.addEventListener('click', () => runAction(button)));
    tabs.forEach(tab => tab.addEventListener('click', () => showTab(tab.dataset.tab)));
    initDebugOverlay();
    initFeeds();
    initFeedAlerts();
    initStationSanity();
    initNetworkGraph();
    initNetworkLandscape();
    networkButtons.forEach(button =>
        button.addEventListener('click', () => showNetworkView(button.dataset.networkView)));
}

export function showAdminEntry() {
    openButton.hidden = false;
    startDebugPolling();
}

export function hideAdminPanel() {
    openButton.hidden = true;
    dialog.close();
    stopDebugPolling();
}

function showTab(name) {
    selectTab(tabs, views, name);
    if (name === 'feeds') refreshFeeds();
    if (name === 'alerts') refreshFeedAlerts();
    if (name === 'stations') refreshStationSanity();
    if (name === 'network') showNetworkView(networkView);
}

/** The Network tab shows the network as a graph (#325) or as a landscape (#349); each loads when first shown. */
function showNetworkView(name) {
    networkView = name;
    networkButtons.forEach(button =>
        button.setAttribute('aria-pressed', String(button.dataset.networkView === name)));
    networkPanes.forEach(pane => { pane.hidden = pane.dataset.networkPane !== name; });
    if (name === 'graph') showNetworkGraph();
    else showNetworkLandscape();
}

// The dialog's padding also targets the dialog itself, so the click position decides
async function runAction(button) {
    const action = ACTIONS[button.dataset.action];
    if (action.confirm && !window.confirm(action.confirm)) return;
    setBusy(true);
    showOutput(`${button.textContent}…`, false);
    // The reload request only answers when it is done, so its progress is polled alongside
    progress.hidden = !action.showsProgress;
    progressBar.value = 0;
    progressText.textContent = 'Starting…';
    const pollTimer = action.showsProgress ? setInterval(refreshProgress, PROGRESS_POLL_INTERVAL_MS) : null;
    try {
        showOutput(JSON.stringify(await action.run(), null, JSON_INDENT), false);
    } catch (e) {
        showOutput(`${button.textContent} failed: ${e.message}`, true);
    } finally {
        clearInterval(pollTimer);
        if (action.showsProgress) await refreshProgress();
        setBusy(false);
    }
}

async function refreshProgress() {
    try {
        renderProgress(await fetchGtfsLoadStatus());
    } catch (e) {
        // Shown instead of hidden, so a backend without the status endpoint doesn't look like a stuck reload
        progressText.textContent = `Progress unavailable: ${e.message}`;
    }
}

function renderProgress(status) {
    progressBar.value = status.parsedPercent;
    const feed = status.currentFeed ? ` (${status.currentFeed})` : '';
    const kpis = [
        PHASE_LABELS[status.phase],
        `feed ${status.feedsDone}/${status.feedsTotal}${feed}`,
        `${Math.round(status.parsedPercent)}% parsed`,
        `${fmtSeconds(status.elapsedSeconds)} elapsed`,
    ];
    if (status.parseEtaSeconds !== null) kpis.push(`~${fmtSeconds(status.parseEtaSeconds)} left`);
    kpis.push(`${status.stationCount.toLocaleString()} stations`,
        `${status.connectionCount.toLocaleString()} connections`);
    progressText.textContent = kpis.join(' · ');
}

function setBusy(busy) {
    actionButtons.forEach(button => { button.disabled = busy; });
}

function showOutput(text, isError) {
    output.textContent = text;
    output.classList.toggle('is-error', isError);
}
