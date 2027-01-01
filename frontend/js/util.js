import { t } from './i18n.js';

// The highest number of changes with a dot colour and size of its own; journeys with more count as this
export const MAX_TRANSFER_LEVEL = 5;

export function transferLevel(changes) {
    return Math.min(changes, MAX_TRANSFER_LEVEL);
}

export function hasCoordinates(lat, lon) {
    return lat != null && lon != null;
}

export function fmtMins(mins) {
    const hours = Math.floor(mins / 60), minutes = mins % 60;
    if (hours === 0) return t('duration.minutes', { minutes });
    return minutes > 0 ? t('duration.hoursMinutes', { hours, minutes }) : t('duration.hours', { hours });
}

/** fmtMins, or nothing for a journey without times (the network reach's). */
export function durationText(minutes) {
    return minutes == null ? '' : fmtMins(minutes);
}

/** Seconds below a minute, otherwise rounded to fmtMins. */
export function fmtSeconds(seconds) {
    return seconds < 60 ? t('duration.seconds', { seconds }) : fmtMins(Math.round(seconds / 60));
}

/**
 * GTFS HH:MM:SS (hours may exceed 23) as the clock's HH:MM, whatever the day: the panel shows no "+1", the duration
 * tells a journey over night or days (#186).
 */
export function fmtGtfsClock(gtfsTime) {
    const [hours, minutes] = gtfsTime.split(':').map(Number);
    return `${String(hours % 24).padStart(2, '0')}:${String(minutes).padStart(2, '0')}`;
}

const BYTES_PER_MB = 1024 * 1024;
const MB_PER_GB = 1024;

export function fmtChanges(count) {
    return t('changes', { count });
}

/** Beside a station or train of the network reach that rides a line without timetable (#297). */
export function untimedBadgeHtml(untimed) {
    if (untimed !== true) return '';
    return `<span class="untimed-badge" title="${escapeHtml(t('journey.untimedTitle'))}">`
        + `${escapeHtml(t('journey.untimed'))}</span>`;
}

/** "direct" for a journey without changes, else the count of changes; nothing when it is unknown. */
export function changesText(transfers) {
    if (transfers == null) return '';
    if (transfers === 0) return t('journey.direct');
    return fmtChanges(transfers);
}

/** File sizes as "12.3 MB", or "1.23 GB" from a GB on. */
export function fmtBytes(bytes) {
    const mb = bytes / BYTES_PER_MB;
    return mb < MB_PER_GB ? `${mb.toFixed(1)} MB` : `${(mb / MB_PER_GB).toFixed(2)} GB`;
}

/** The stored value of the key, or null, also where the browser blocks storage (private windows). */
export function readStored(key) {
    try {
        return localStorage.getItem(key);
    } catch {
        return null;
    }
}

/** Stores the value; where the browser blocks storage, the choice lasts only for this page. */
export function store(key, value) {
    try {
        localStorage.setItem(key, value);
    } catch {
        // Blocked: the next visit starts from the defaults
    }
}

const HTML_ESCAPES = { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' };

/** GTFS names are untrusted text; escape them before they go into innerHTML. */
export function escapeHtml(value) {
    return String(value ?? '').replace(/[&<>"']/g, ch => HTML_ESCAPES[ch]);
}

/** A small ISO country code pill after a station name; nothing when the country is unknown. */
export function countryBadgeHtml(country) {
    return country ? ` <span class="country-badge">${escapeHtml(country)}</span>` : '';
}

// Letters that NFD does not split into a base letter plus accent, folded as the server's search folds them
const UNSPLIT_LETTERS = { ß: 'ss', ø: 'o', ł: 'l', đ: 'd', æ: 'ae', œ: 'oe', ı: 'i' };

/** The text without accents and in lower case, as searches and filters compare names. */
export function normalized(text) {
    return (text ?? '').normalize('NFD').replace(/\p{Diacritic}/gu, '').toLowerCase()
        .replace(/[ßøłđæœı]/g, letter => UNSPLIT_LETTERS[letter]);
}

/** Reads a colour or size defined as a CSS variable in tokens.css, so the map uses the same palette as the UI. */
export function cssVar(name) {
    return getComputedStyle(document.documentElement).getPropertyValue(name).trim();
}

/**
 * A backdrop click targets the dialog itself. Checking where the press started keeps a text selection dragged out
 * of the dialog from closing it.
 */
export function closeOnBackdropClick(dialog) {
    let pressStartedOutside = false;
    dialog.addEventListener('pointerdown', event => { pressStartedOutside = isOutsideDialog(dialog, event); });
    dialog.addEventListener('click', event => {
        if (pressStartedOutside && isOutsideDialog(dialog, event)) dialog.close();
    });
}

export function isTouchScreen() {
    return matchMedia('(pointer: coarse)').matches;
}

/** Whether the visitor turned on data saving; only Chromium tells. */
export function savesData() {
    return navigator.connection?.saveData === true;
}

/** Selects the whole text on a mouse press, whose mouseup would clear the selection again. */
export function selectForMouse(input) {
    input.select();
    input.addEventListener('mouseup', e => e.preventDefault(), { once: true });
}

/** A click on a [data-tab] button of root shows the [data-view] panel named like it and hides the others. */
export function initTabs(root, onShown = () => {}) {
    const tabs = root.querySelectorAll('[data-tab]');
    const views = root.querySelectorAll('[data-view]');
    tabs.forEach(tab => tab.addEventListener('click', () => {
        selectTab(tabs, views, tab.dataset.tab);
        onShown(tab.dataset.tab);
    }));
}

function selectTab(tabs, views, name) {
    tabs.forEach(tab => {
        const active = tab.dataset.tab === name;
        tab.classList.toggle('is-active', active);
        tab.setAttribute('aria-selected', String(active));
    });
    views.forEach(view => { view.hidden = view.dataset.view !== name; });
}

function isOutsideDialog(dialog, event) {
    if (event.target !== dialog) return false;
    const rect = dialog.getBoundingClientRect();
    return event.clientX < rect.left || event.clientX > rect.right
        || event.clientY < rect.top || event.clientY > rect.bottom;
}

const STATUS_LOGGERS = { error: console.error, info: console.log };

/** type is 'info' or 'error'; the message replaces the previous one in the notices over the map. */
export function showStatus(type, message) {
    STATUS_LOGGERS[type]('Status:', message);
    const statusMessage = document.getElementById('statusMessage');
    statusMessage.textContent = message;
    statusMessage.className = `notice status-${type}`;
    statusMessage.hidden = false;
}

export function clearStatus() {
    document.getElementById('statusMessage').hidden = true;
}

/** '#rrggbb' as [r, g, b]. */
export function hexToRgb(hex) {
    return [1, 3, 5].map(i => parseInt(hex.slice(i, i + 2), 16));
}

export function lerpColor(hexA, hexB, t) {
    const a = hexToRgb(hexA);
    const b = hexToRgb(hexB);
    const [r, g, bl] = a.map((v, i) => Math.round(v + (b[i] - v) * t));
    return `rgb(${r},${g},${bl})`;
}
