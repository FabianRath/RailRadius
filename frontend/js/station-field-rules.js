// Which stations a page's own station field suggests (#466). DOM-free, for node --test.
import { findStations } from './network-graph-rules.js';
import { normalized } from './util.js';

/**
 * A search over stations given as their names, one station's one or several (the one shown first, then others it is
 * found by), and their weights: (query, limit) answers the positions of the matching stations, exact names first,
 * then names starting with the query, each by weight.
 */
export function stationMatcher(names, weights) {
    const folded = [];
    const stationOf = [];
    names.forEach((own, station) => {
        for (const name of new Set(own)) {
            folded.push(normalized(name));
            stationOf.push(station);
        }
    });
    const aliasWeights = stationOf.map(station => weights[station]);
    return (query, limit) => {
        const hits = findStations(folded, aliasWeights, query, folded.length);
        return [...new Set(hits.map(hit => stationOf[hit]))].slice(0, limit);
    };
}
