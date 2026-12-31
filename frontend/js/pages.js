// The pages of the site (#466), all one index.html: which one an address names. DOM-free.

export const PAGES = [
    { name: 'search', paths: ['/', '/index.html'] },
    { name: 'landscape', paths: ['/landscape'], titleKey: 'landscape.title' },
    { name: 'graph', paths: ['/graph'], titleKey: 'graph.title' },
];

/** The page's name; the search's for any address no other page has. */
export function pageOf(pathname) {
    return (PAGES.find(page => page.paths.includes(pathname)) ?? PAGES[0]).name;
}
