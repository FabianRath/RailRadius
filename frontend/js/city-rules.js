// Where a search starts (#423): at a station, or at all stations of a city at once. A city comes from the station
// search and /stations/{id} like a station, with its stations in `cityStations`, the main one first. DOM-free.

/** The stations a search from the start begins at. */
export function startStations(start) {
    return start.cityStations ?? [start];
}

/** The station that stands for the start where only stations are known: a city's main one. */
export function mainStation(start) {
    return startStations(start)[0];
}
