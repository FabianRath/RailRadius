// Each page's own address, with its query and hash, kept while another page is shown: the tabs lead there, Back and
// Forward restore it, and a page never writes into another's address (#467).
import { addressWithQuery, homeOf, pageOf } from './pages.js';

const addresses = new Map();
let changed = () => {};

export function pageAddress(name) {
    return addresses.get(name) ?? homeOf(name);
}

/** Calls back now and whenever a page's address changes. */
export function onPageAddresses(callback) {
    changed = callback;
    callback();
}

/** Keeps the address the browser shows as its page's. */
export function keepShownAddress() {
    keep(pageOf(location.pathname), location.pathname + location.search + location.hash);
}

/** Gives the page's address this query; the browser shows it at once if it is at that page, else on the way back. */
export function setPageQuery(name, query) {
    const address = addressWithQuery(pageAddress(name), query);
    if (pageOf(location.pathname) === name) history.replaceState(history.state, '', address);
    keep(name, address);
}

/** A new history entry at the page's address. */
export function pushPageAddress(name) {
    history.pushState(null, '', pageAddress(name));
}

/**
 * After Back or Forward: answers the page gone to and gives the history entry that page's address as it is now, as the
 * page is shown as it was left, not as the entry found it.
 */
export function restorePageAddress() {
    const name = pageOf(location.pathname);
    if (addresses.has(name)) history.replaceState(history.state, '', addresses.get(name));
    else keepShownAddress();
    return name;
}

function keep(name, address) {
    addresses.set(name, address);
    changed();
}
