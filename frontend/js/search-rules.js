// The From field's rules: what its text stands for, and which result the keyboard marks.
import { distanceKm } from './region-rules.js';
import { normalized } from './result-list-rules.js';
import { stationName } from './station-names.js';

// Stations of one name this close are taken as one town's (Oslo's airport is 36 km out, Bruck an der Mur and Bruck an
// der Leitha are 130 km apart)
const SAME_TOWN_KM = 50;
// Measured by connections, Newport in Wales is 3.3 times the one in Australia; Neustadt twice the next Neustadt
const CLEARLY_BIGGER = 3;

/** Whether the field's text is the chosen station's name; false while none is chosen (chosenName null). */
export function namesChosenStation(text, chosenName) {
    return chosenName !== null && text === chosenName;
}

/**
 * Whether a click into the field selects its whole text rather than setting the cursor: when the field has the focus
 * already, as on a first visit, and still names the chosen station, which typing should replace. A click that brings
 * the focus selects through the focus, and a text being typed stays editable by mouse.
 */
export function clickSelectsAll(hasFocus, text, chosenName) {
    return hasFocus && namesChosenStation(text, chosenName);
}

/**
 * The station a typed text stands for, of its search's results ({ id, name, latitude, longitude, connections }, best
 * connected first): the one with exactly this name, else the first with the text as whole words in its name, else the
 * only result. None where the visitor has to choose, because the text may as well mean a station of another town, and
 * none if nothing matches, the search failed (stations null) or the text has changed since it was searched. The
 * results alone don't tell: the search finds Venice for "Nice" and Béthune for "Thun".
 */
export function bestMatch(stations, searchedText, text) {
    if (!stations || searchedText !== text) return null;
    const typed = words(text);
    const containing = stations.filter(station => namesOf(station).some(name => ` ${name} `.includes(` ${typed} `)));
    const exact = containing.filter(station => namesOf(station).includes(typed));
    const [best] = exact.length > 0 ? exact : containing;
    if (!best) return stations.length === 1 ? stations[0] : null;
    const [alike, others] = exact.length > 0 ? [exact, containing] : [containing, stations];
    const elsewhere = station => distanceKm(station, best) > SAME_TOWN_KM;
    const isAmbiguous = alike.some(station => elsewhere(station)
            && station.connections * CLEARLY_BIGGER > best.connections)
        || others.some(station => elsewhere(station) && station.connections > best.connections * CLEARLY_BIGGER);
    return isAmbiguous ? null : best;
}

/** The station's own name and the one shown for it, as words. */
function namesOf(station) {
    return [station.name, stationName(station.id, station.name)].map(words);
}

/** The text in lower case without accents and signs, its words apart by single spaces. */
function words(text) {
    return normalized(text).split(/[^\p{L}\p{N}]+/u).filter(Boolean).join(' ');
}

/** The index marked after an arrow key: step 1 or -1 from the marked one (-1: none), around the ends of the list. */
export function nextMarked(marked, step, count) {
    if (marked < 0) return step > 0 ? 0 : count - 1;
    return (marked + step + count) % count;
}
