// The stations of the server's stream, which leaves out the names and places the page has from /api/station-labels.

/**
 * The stations of a stream's event ({ transfers, ids, minutes, days, departures, coveredDays, estimated, untimed,
 * others }) as the browser engine finds them (stationsOfRows); labels are the ones the page asked with, by station ID. A station they don't have is
 * left out, as the map couldn't place it: the server's data was updated while it searched.
 */
export function stationsOfEvent({ transfers, ids = [], minutes, days, departures, coveredDays, estimated = [],
    untimed = [], others = [] }, labels = new Map()) {
    const found = ids.map((stopId, i) => {
        const { name, country, latitude, longitude } = labels.get(stopId) ?? {};
        return {
            stopId, stopName: name, country, latitude, longitude, transfers, totalDurationMinutes: minutes?.[i],
            ...(days && { days: days[i], departures: departures[i] }),
            ...(coveredDays && { coveredDays: coveredDays[i] })
        };
    });
    estimated.forEach(place => { found[place].estimatedOnly = true; });
    untimed.forEach(place => { found[place].untimed = true; });
    return [...found.filter(({ stopId }) => labels.has(stopId)), ...others];
}
