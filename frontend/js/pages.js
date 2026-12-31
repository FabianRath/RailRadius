// The pages of the site (#466, #467), all one index.html, in the order of their tabs: which one an address names and
// what switching between them needs. DOM-free.

export const PAGES = [
    { name: 'search', paths: ['/', '/index.html'] },
    { name: 'landscape', paths: ['/landscape'], titleKey: 'landscape.title' },
    { name: 'graph', paths: ['/graph'], titleKey: 'graph.title' },
];

/** The page's name; the search's for any address no other page has. */
export function pageOf(pathname) {
    return (PAGES.find(page => page.paths.includes(pathname)) ?? PAGES[0]).name;
}

/** The page's address before it has a query of its own. */
export function homeOf(name) {
    return PAGES.find(page => page.name === name).paths[0];
}

/** The way the pages slide: 'left' to a tab further right, 'right' to one further left. */
export function slideDirection(from, to) {
    const place = name => PAGES.findIndex(page => page.name === name);
    return place(to) > place(from) ? 'left' : 'right';
}

/** The address (path, query, hash) with another query. */
export function addressWithQuery(address, query) {
    const hashAt = address.indexOf('#');
    const hash = hashAt < 0 ? '' : address.slice(hashAt);
    return `${address.split(/[?#]/)[0]}?${query}${hash}`;
}

/** The query of an address, with its "?", or ''. */
export function queryOf(address) {
    const query = address.split('#')[0];
    const start = query.indexOf('?');
    return start < 0 ? '' : query.slice(start);
}

/** Whether the other pages are loaded before they are asked for: not on a phone, nor with data saving on. */
export function mayLoadAhead({ phone, saveData }) {
    return !phone && !saveData;
}
