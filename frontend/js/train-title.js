// The title of a train in a journey (#197). DOM-free, so node --test can import it.
import { t } from './i18n.js';

// "Rijeka - Zagreb Glavni kolodvor", "Baku — Tbilisi": where the line runs, which the direction says already
const ROUTE_DESCRIPTION = /\s[-–—→]\s/u;
// "S 5584", "Os 11917", "TGV INOUI 8401", "EC/IC 117"
const CATEGORY_AND_NUMBER = /^(\p{L}[\p{L} /]*) (\d.*)$/u;
// Shorter numbers are lines ("40" of Stockholm's commuter trains)
const BARE_TRAIN_NUMBER = /^\d{3,}$/;

/**
 * What is written on the train, with its number where the feed has one, so it can be found on the operator's site.
 * Feeds split it differently between route name and train number: "Ex 42" + "42", "ICE" + "2", "A10-1" + "RJ 658",
 * "S4" + "S 5584", "RB10" + "25651", "IC5" + "5" (a Swiss line, whose trains have no number).
 */
export function trainTitle({ trainName: name, trainNumber: number }) {
    if (!number) return !name || BARE_TRAIN_NUMBER.test(name) ? numberTitle(name) : name;
    if (name === number || ` ${name ?? ''} `.includes(` ${number} `)) return name;
    const [, category, digits] = CATEGORY_AND_NUMBER.exec(number) ?? [];
    if (category) return name && isLineOf(name, category) ? `${name} (${digits})` : number;
    if (!name || ROUTE_DESCRIPTION.test(name) || /^\d+$/.test(name)) return numberTitle(number);
    if (number.startsWith(name) || lineNumber(name) === number) return number.startsWith(name) ? number : name;
    return /\d/.test(name) ? `${name} (${number})` : `${name} ${number}`;
}

function numberTitle(number) {
    if (!number) return t('journey.train');
    return /^\d+$/.test(number) ? t('journey.trainNumber', { number }) : number;
}

/** Whether a route name is a line of the category: "S4" of "S", not "A10" of "RJ". */
function isLineOf(name, category) {
    return name.startsWith(category) && /^\s?\d/.test(name.slice(category.length));
}

/** The "57" of the line "IR57"; empty for another name. */
function lineNumber(name) {
    return /^\p{L}+\s?(\d+)$/u.exec(name)?.[1] ?? '';
}
