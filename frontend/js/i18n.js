// The interface's language (#185): message lookup with English as the fallback, and the language's number, region
// and weekday names. DOM-free, so the rules modules can translate too; language.js applies it to the page.
import en from './i18n/en.js';
import de from './i18n/de.js';

// English first: the fallback, and the source every other catalogue translates
export const CATALOGUES = { en, de };
export const FALLBACK_LANGUAGE = 'en';

// 2023-01-02 was a Monday, so day ISO n (1 = Monday) is this date plus n - 1 days
const A_MONDAY_UTC_MS = Date.UTC(2023, 0, 2);
const DAY_MS = 24 * 60 * 60 * 1000;

let language = FALLBACK_LANGUAGE;
let pluralRules = new Intl.PluralRules(language);
let numberFormat = new Intl.NumberFormat(language);

/** The language to show: the stored choice, else the browser's first one we have, else English. */
export function pickLanguage(storedLanguage, browserLanguages) {
    if (isKnown(storedLanguage)) return storedLanguage;
    const known = (browserLanguages ?? [])
        .map(tag => tag.toLowerCase().split('-')[0])
        .find(isKnown);
    return known ?? FALLBACK_LANGUAGE;
}

export function setLanguage(newLanguage) {
    language = isKnown(newLanguage) ? newLanguage : FALLBACK_LANGUAGE;
    pluralRules = new Intl.PluralRules(language);
    numberFormat = new Intl.NumberFormat(language);
}

export function getLanguage() {
    return language;
}

/**
 * The message for key in the current language, English where it has none. {name} placeholders are filled from
 * params, numbers in the language's format; a message with forms per plural category picks by params.count.
 */
export function t(key, params = {}) {
    const message = CATALOGUES[language][key] ?? CATALOGUES[FALLBACK_LANGUAGE][key];
    // Only a caller's typo, as English has every key: showing nothing beats showing the key
    if (message === undefined) {
        console.error('No message for key', key);
        return '';
    }
    const text = typeof message === 'string' ? message : pluralForm(message, params.count);
    return text.replace(/\{(\w+)}/g, (placeholder, name) => name in params ? formatParam(params[name]) : placeholder);
}

export function fmtNumber(value) {
    return numberFormat.format(value);
}

/** A country's name, e.g. "Austria" for "AT"; a code the browser doesn't know (made up, non-ISO) as it is. */
export function regionName(code) {
    try {
        return new Intl.DisplayNames([language], { type: 'region' }).of(code) ?? code;
    } catch {
        return code;
    }
}

/** A weekday's short name, e.g. "Mon" for 1 (ISO numbering, 1 = Monday). */
export function weekdayName(isoDay) {
    return formatUtc(new Date(A_MONDAY_UTC_MS + (isoDay - 1) * DAY_MS), { weekday: 'short' });
}

/** A date's short name with its weekday, e.g. "Fri, Dec 4" for "2026-12-04". */
export function dateName(isoDate) {
    return formatUtc(new Date(isoDate), { weekday: 'short', day: 'numeric', month: 'short' });
}

/** A date in full, e.g. "December 31, 2026" for "2026-12-31". */
export function fullDateName(isoDate) {
    return formatUtc(new Date(isoDate), { day: 'numeric', month: 'long', year: 'numeric' });
}

/** A date's day and month, e.g. "Dec 4" for "2026-12-04". */
export function dayMonthName(isoDate) {
    return formatUtc(new Date(isoDate), { day: 'numeric', month: 'short' });
}

// A date-only ISO string is midnight UTC, so formatted in UTC it keeps its day
function formatUtc(date, options) {
    return new Intl.DateTimeFormat(language, { ...options, timeZone: 'UTC' }).format(date);
}

function pluralForm(forms, count) {
    return forms[pluralRules.select(count ?? 0)] ?? forms.other;
}

function formatParam(value) {
    return typeof value === 'number' ? numberFormat.format(value) : String(value);
}

// hasOwn, as "in" would also accept inherited names such as "toString", e.g. from a tampered storage value
function isKnown(code) {
    return typeof code === 'string' && Object.hasOwn(CATALOGUES, code);
}
