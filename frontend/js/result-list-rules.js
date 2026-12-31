// The list of reached stations (#252): which stations a filter keeps and in which order they are listed. DOM-free, so
// node --test can import it.
import { getLanguage, regionName } from './i18n.js';
import { stationName } from './station-names.js';
import { normalized } from './util.js';

export const SORT_ORDERS = { time: 'time', changes: 'changes' };

/**
 * The stations ({ stopId, stopName, country, transfers, totalDurationMinutes }) the filter text keeps, in the sort
 * order: by journey time or by changes, each with the other as the tie-breaker, then by name. A station without a
 * journey time comes last.
 */
export function listedStations(stations, sort, filter) {
    const needle = normalized(filter.trim());
    const all = Array.from(stations);
    const kept = needle ? all.filter(matcherOf(needle)) : all;
    const collator = new Intl.Collator(getLanguage());
    const byName = (a, b) => collator.compare(stationName(a.stopId, a.stopName) ?? '',
        stationName(b.stopId, b.stopName) ?? '');
    const bySort = comparatorOf(sort);
    return kept.sort((a, b) => bySort(a, b) || byName(a, b));
}

/**
 * The stations that need a name for the first `count` rows, of those that came without one (#481): these rows and all
 * that tie with the last of them, as names order ties. A filter text looks at every name, so then all of them.
 */
export function namelessFor(stations, sort, filter, count) {
    const all = Array.from(stations);
    const nameless = all.filter(station => station.stopName === undefined);
    if (nameless.length === 0 || filter.trim() || all.length <= count) return nameless;
    const bySort = comparatorOf(sort);
    const last = [...all].sort(bySort)[count - 1];
    return nameless.filter(station => bySort(station, last) <= 0);
}

/** By journey time or by changes, each with the other as the tie-breaker. */
function comparatorOf(sort) {
    const byTime = (a, b) => durationOf(a) - durationOf(b);
    const byChanges = (a, b) => a.transfers - b.transfers;
    const [first, second] = sort === SORT_ORDERS.changes ? [byChanges, byTime] : [byTime, byChanges];
    // Two stations without a time differ by NaN, which counts as equal here
    return (a, b) => first(a, b) || second(a, b) || 0;
}

function durationOf(station) {
    return station.totalDurationMinutes ?? Number.POSITIVE_INFINITY;
}

/**
 * Matches the station's name in the interface language, its own name, its country's ISO code (whole) or the
 * country's name in the interface language, ignoring case and accents.
 */
function matcherOf(needle) {
    // One check per country rather than per station: there are thousands of stations and few countries
    const countries = new Map();
    const countryMatches = code => {
        if (!countries.has(code)) {
            countries.set(code, normalized(code) === needle || normalized(regionName(code)).includes(needle));
        }
        return countries.get(code);
    };
    return station => {
        const shown = stationName(station.stopId, station.stopName);
        return normalized(shown ?? '').includes(needle)
            // Most stations have no other name in the language: the same text is not normalized twice
            || (shown !== station.stopName && normalized(station.stopName).includes(needle))
            || (station.country != null && countryMatches(station.country));
    };
}
