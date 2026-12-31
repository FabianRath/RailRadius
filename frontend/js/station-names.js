// Station names in the interface language (#205). The server's /api/station-names holds, by station ID, only the
// names that differ from a station's own: cities translated ("Vienna Meidling"), names without Latin letters
// romanized. DOM-free, so node --test can import it.
let namesById = new Map();
// By the key of a station a numbered answer names (#481): their names come with the files of names by area
const numberedNames = new Map();
// The two answers they are of: the timetables' stations, and those that only lines without timetable serve (#297)
let timetableNames = {};
let untimedNames = {};
// The load of the second, once asked for; null again after a failure
let untimedLoad = null;

/** Takes the server's answer, station ID → name in the interface language. */
export function setStationNames(byId) {
    timetableNames = byId;
    joinNames();
}

/**
 * Loads the names of the stations without timetable, far more than the others, which only the network reach shows:
 * fetchNames answers them. Once per page, and again at the next call after a failure. Resolves once it has ended.
 */
export function loadUntimedStationNames(fetchNames) {
    untimedLoad ??= fetchNames()
        .then(byId => {
            untimedNames = byId;
            joinNames();
        })
        .catch(error => {
            untimedLoad = null;
            console.warn('Stations without timetable keep their own names:', error);
        });
    return untimedLoad;
}

/** Resolves once the load of those names has ended; at once if none was asked for. */
export function untimedStationNamesSettled() {
    return untimedLoad ?? Promise.resolve();
}

function joinNames() {
    namesById = new Map([...Object.entries(timetableNames), ...Object.entries(untimedNames)]);
}

/** The names set last, by stop id. Each answer that comes makes a new Map, so comparing identity shows a change. */
export function stationNames() {
    return namesById;
}

export function setNumberedName(key, name) {
    numberedNames.set(key, name);
}

/** The name to show for a station: in the interface language, else the name it was given. */
export function stationName(id, name) {
    return numberedNames.get(id) ?? namesById.get(id) ?? name;
}

/** The station's own name, as on signs and tickets, when the name shown differs from it; else null. */
export function localStationName(id, name) {
    const shown = numberedNames.get(id) ?? namesById.get(id);
    return shown !== undefined && shown !== name ? name : null;
}
