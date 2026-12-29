// Station names in the interface language (#205). The server's /api/station-names holds, by station ID, only the
// names that differ from a station's own: cities translated ("Vienna Meidling"), names without Latin letters
// romanized. DOM-free, so node --test can import it.
let namesById = new Map();

/** Takes the server's answer, station ID → name in the interface language. */
export function setStationNames(byId) {
    namesById = new Map(Object.entries(byId));
}

/** The names set last, by stop id. Each setStationNames makes a new Map, so comparing identity shows a change. */
export function stationNames() {
    return namesById;
}

/** The name to show for a station: in the interface language, else the name it was given. */
export function stationName(id, name) {
    return namesById.get(id) ?? name;
}

/** The station's own name, as on signs and tickets, when the name shown differs from it; else null. */
export function localStationName(id, name) {
    const shown = namesById.get(id);
    return shown !== undefined && shown !== name ? name : null;
}
