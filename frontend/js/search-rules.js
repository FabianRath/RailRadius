// The From field's rules: which result a typed text stands for, and which one the keyboard marks.
import { distanceKm } from './region-rules.js';
import { stationName } from './station-names.js';
import { normalized } from './util.js';

// Stations of one name this close are taken as one town's (Oslo's airport is 36 km out, Bruck an der Mur and Bruck an
// der Leitha are 130 km apart)
const SAME_TOWN_KM = 50;
const MIN_QUERY_LENGTH = 2;
// A name in one of these scripts can be a single character (津)
const ONE_CHARACTER_NAMES = /[\p{Script=Han}\p{Script=Hangul}\p{Script=Hiragana}\p{Script=Katakana}]/u;
// Measured by connections, Newport in Wales is 3.3 times the one in Australia; Neustadt twice the next Neustadt
const CLEARLY_BIGGER = 3;
// What a typed text is in a result's names, worst first. otherName: not in them, so the search knows the station by a
// name the page doesn't (a translation)
const FITS = { insideWord: 0, wordStart: 1, otherName: 2, words: 3, name: 4 };

/** Whether the text is long enough to search for. */
export function isSearchable(text) {
    return text.length >= MIN_QUERY_LENGTH || ONE_CHARACTER_NAMES.test(text);
}

/**
 * The station a typed text stands for, of its search's results ({ id, name, latitude, longitude, connections }, the
 * best fit first, then the one with the most next stations): the one with exactly this name, else the first with the
 * text as whole words in its name, else the only result. None where the visitor has to choose, because the text may as
 * well mean a station of another town or a better connected one of this town, and none if nothing matches, the search
 * failed (stations null) or the text has changed since it was searched. The results alone don't tell: the search finds
 * Venice for "Nice", Béthune for "Thun", only Kırkikievler for "Kiev" and, as a typing error, only Ondres for
 * "Londres".
 */
export function bestMatch(stations, searchedText, text) {
    if (!stations || searchedText !== text) return null;
    const typed = words(text);
    const fitting = fit => stations.filter(station => fitOf(typed, station) >= fit);
    const isExact = fitting(FITS.name).length > 0;
    const alike = fitting(isExact ? FITS.name : FITS.words);
    const others = fitting(isExact ? FITS.otherName : FITS.wordStart);
    const [best] = alike;
    if (!best) return stations.length === 1 ? others.find(station => sharesBeginning(typed, station)) ?? null : null;
    const elsewhere = station => distanceKm(station, best) > SAME_TOWN_KM;
    const isAmbiguous = alike.some(station => elsewhere(station)
            && station.connections * CLEARLY_BIGGER > best.connections)
        || others.some(station => elsewhere(station) && station.connections > best.connections * CLEARLY_BIGGER)
        // The first is not always the main station: Copenhagen Syd, Florence Campo Marte
        || (!isExact && others.some(station => !elsewhere(station) && station.connections > best.connections));
    return isAmbiguous ? null : best;
}

/**
 * The results as the list shows them: the station the text stands for first, as the search may rank another above it
 * (Manchester Oxford Road for "Oxford"). Enter takes the first.
 */
export function suggestions(stations, text) {
    const best = bestMatch(stations, text, text);
    return best ? [best, ...stations.filter(station => station !== best)] : stations;
}

/** How well the text fits a result, one of FITS. */
function fitOf(typed, station) {
    const names = [station.name, stationName(station.id, station.name)].map(words);
    if (names.includes(typed)) return FITS.name;
    if (names.some(name => ` ${name} `.includes(` ${typed} `))) return FITS.words;
    if (!names.some(name => name.includes(typed))) return FITS.otherName;
    return names.some(name => ` ${name}`.includes(` ${typed}`)) ? FITS.wordStart : FITS.insideWord;
}

/** Whether a word of the station's names begins with one of the typed words. */
function sharesBeginning(typed, station) {
    const names = ` ${words(station.name)} ${words(stationName(station.id, station.name))}`;
    return typed.split(' ').some(word => names.includes(` ${word}`));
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
