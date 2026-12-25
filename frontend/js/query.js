import { fmtMins } from './util.js';
import { t } from './i18n.js';

// The longest wait at a change the backend allows (SearchOptions.MAX_TRANSFER_WAIT_MINUTES)
const MAX_WAIT_MINUTES = 360;
// The networks a search can show, named as the request's mode: live (a request without a mode searches it), the
// theoretical network (#280), and the network reach without times (#281)
export const MODES = { live: 'live', theoretical: 'theoretical', network: 'network' };
// How far ahead the trains' days count, named as the request's horizon (#274): the next 4 weeks (a request without a
// horizon searches them) or the whole timetable
export const HORIZONS = { fourWeeks: '4w', wholeTimetable: 'all' };

/** Each number's bounds. The backend rejects values outside them (B41), so values are clamped to them. */
export const QUERY_BOUNDS = {
    maxTransfers: { min: 0, max: 10 },
    maxJourneyHours: { min: 0.5, max: 24 },
    minWaitMinutes: { min: 0, max: MAX_WAIT_MINUTES },
    maxWaitMinutes: { min: 1, max: MAX_WAIT_MINUTES }
};

// Links leave out values at their default, so changing one changes what existing links mean. They differ from the
// backend's on purpose: those only fill in what a request leaves out, and the form always sends the waits.
const DEFAULT_QUERY = {
    maxTransfers: 1,
    maxJourneyHours: null,
    waitLimited: true,
    minWaitMinutes: 5,
    maxWaitMinutes: 180,
    mode: MODES.live,
    horizon: HORIZONS.fourWeeks
};

// An empty field means no transfers and no min wait, but the usual max wait rather than its smallest (B57)
const EMPTY_FIELD_QUERY = {
    maxTransfers: QUERY_BOUNDS.maxTransfers.min,
    maxJourneyHours: null,
    minWaitMinutes: QUERY_BOUNDS.minWaitMinutes.min,
    maxWaitMinutes: DEFAULT_QUERY.maxWaitMinutes
};

const PARSERS = {
    maxTransfers: parseWhole,
    maxJourneyHours: parseFloat,
    minWaitMinutes: parseWhole,
    maxWaitMinutes: parseWhole
};

/** The query the untouched form holds. */
export function defaultQuery() {
    return { ...DEFAULT_QUERY };
}

/**
 * The query from the form's field texts (keyed like a query), its wait-limit switch, its mode and its horizon. Text
 * that is no number gives the empty field's value; a number, also 0, is clamped to its bounds.
 */
export function parseQuery(texts, waitLimited, mode, horizon) {
    return { ...queryOf(texts, waitLimited, EMPTY_FIELD_QUERY), mode, horizon };
}

/**
 * The query from untrusted request parameters (requestParamsOf's keys, a missing one null), as a link holds them.
 * Text that is no number keeps the default, an unknown mode is the live network, an unknown horizon 4 weeks. A link
 * holds no wait switch (B56): the whole wait range is what the limit switched off sends, so it turns the limit off,
 * with the waits back at their defaults for when it is turned on.
 */
export function parseLinkedQuery(texts) {
    const query = {
        ...queryOf({
            maxTransfers: texts.maxTransfers,
            maxJourneyHours: texts.maxJourneyHours,
            minWaitMinutes: texts.minTransferMinutes,
            maxWaitMinutes: texts.maxTransferMinutes
        }, true, DEFAULT_QUERY),
        mode: Object.values(MODES).includes(texts.mode) ? texts.mode : MODES.live,
        horizon: Object.values(HORIZONS).includes(texts.horizon) ? texts.horizon : HORIZONS.fourWeeks
    };
    const limitOff = query.minWaitMinutes === 0 && query.maxWaitMinutes === MAX_WAIT_MINUTES;
    if (!limitOff) return query;
    return {
        ...query,
        waitLimited: false,
        minWaitMinutes: DEFAULT_QUERY.minWaitMinutes,
        maxWaitMinutes: DEFAULT_QUERY.maxWaitMinutes
    };
}

/**
 * Whether the backend accepts the query's waits: the min not above the max (B52). Off, or in the network reach, which
 * sends none, the range is always valid.
 */
export function waitRangeIsValid(query) {
    return !query.waitLimited || !hasTimes(query) || query.minWaitMinutes <= query.maxWaitMinutes;
}

/** Whether the query's results have journey times: all but the network reach's (#281). */
export function hasTimes(query) {
    return query.mode !== MODES.network;
}

/** The wait range the search will use, in short. */
export function waitHint(query) {
    // Off still has the backend's ceiling (B41)
    if (!query.waitLimited) return t('options.waitMax', { duration: fmtMins(MAX_WAIT_MINUTES) });
    return t('options.waitRange', { min: query.minWaitMinutes, max: query.maxWaitMinutes });
}

/**
 * The search options from the start station; with the wait limit off, the whole range the backend allows. The mode
 * only for another network than the live one and the horizon only for the whole timetable, so a default search sends
 * what it always sent. The network reach ignores the waits and the days, so it sends neither: its searches from one
 * station with equal changes are one on the server.
 */
export function searchOptionsOf(stationId, query) {
    if (!hasTimes(query)) return { stationId, maxTransfers: query.maxTransfers, mode: query.mode };
    const options = {
        stationId,
        maxTransfers: query.maxTransfers,
        minTransferMinutes: query.waitLimited ? query.minWaitMinutes : 0,
        maxTransferMinutes: query.waitLimited ? query.maxWaitMinutes : MAX_WAIT_MINUTES
    };
    const mode = requestModeOf(query);
    if (mode) options.mode = mode;
    if (query.horizon === HORIZONS.wholeTimetable) options.horizon = query.horizon;
    return options;
}

/** The mode a request names for the query; none for the live network, so a live request sends what it always sent. */
export function requestModeOf(query) {
    return query.mode === MODES.live ? undefined : query.mode;
}

/**
 * What a search request sends: the search options, plus the journey-hours limit when there is one and the results
 * have times.
 */
export function requestParamsOf(stationId, query) {
    const params = searchOptionsOf(stationId, query);
    if (query.maxJourneyHours != null && hasTimes(query)) params.maxJourneyHours = query.maxJourneyHours;
    return params;
}

function queryOf(texts, waitLimited, fallback) {
    const query = { waitLimited };
    Object.entries(QUERY_BOUNDS).forEach(([key, bounds]) => {
        const value = PARSERS[key](texts[key]);
        query[key] = Number.isNaN(value) ? fallback[key] : Math.min(bounds.max, Math.max(bounds.min, value));
    });
    return query;
}

function parseWhole(text) {
    return parseInt(text, 10);
}
