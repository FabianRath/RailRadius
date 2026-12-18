// The list of reached stations (#252): which stations a filter keeps and in which order they are listed. DOM-free, so
// node --test can import it.
import { getLanguage, regionName } from './i18n.js';
import { stationName } from './station-names.js';

export const SORT_ORDERS = { time: 'time', changes: 'changes' };

/**
 * The stations ({ stopId, stopName, country, transfers, totalDurationMinutes }) the filter text keeps, in the sort
 * order: by journey time or by changes, each with the other as the tie-breaker, then by name. A station without a
 * journey time comes last.
 */
export function listedStations(stations, sort, filter) {
    const needle = normalized(filter.trim());
    const kept = needle ? stations.filter(matcherOf(needle)) : [...stations];
    const collator = new Intl.Collator(getLanguage());
    const byName = (a, b) => collator.compare(stationName(a.stopId, a.stopName), stationName(b.stopId, b.stopName));
    const byTime = (a, b) => durationOf(a) - durationOf(b);
    const byChanges = (a, b) => a.transfers - b.transfers;
    const [first, second] = sort === SORT_ORDERS.changes ? [byChanges, byTime] : [byTime, byChanges];
    return kept.sort((a, b) => first(a, b) || second(a, b) || byName(a, b));
}

function durationOf(station) {
    return station.totalDurationMinutes ?? Number.POSITIVE_INFINITY;
}

/**
 * Matches the station's name in the interface language, its own name, its country's ISO code (whole) or the
 * country's name in the interface language, ignoring case and accents.
 */
function matcherOf(needle) {
    // One lookup per country rather than per station: there are thousands of stations and few countries
    const countryNames = new Map();
    const countryName = code => {
        if (!countryNames.has(code)) countryNames.set(code, normalized(regionName(code)));
        return countryNames.get(code);
    };
    return station => normalized(stationName(station.stopId, station.stopName)).includes(needle)
        || normalized(station.stopName).includes(needle)
        || (station.country != null
            && (normalized(station.country) === needle || countryName(station.country).includes(needle)));
}

export function normalized(text) {
    return (text ?? '').normalize('NFD').replace(/\p{Diacritic}/gu, '').toLowerCase();
}
