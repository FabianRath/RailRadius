// Shows one of the pages of js/pages.js: its bar and view (.page[data-page]), its title, its tab and, on phones, the
// language, theme and info buttons over its view.
import { PAGES } from './pages.js';
import { onPageAddresses, pageAddress } from './page-address.js';
import { t } from './i18n.js';

// Where the buttons leave the strip for the page's view; the same width as in css/app.css
const phone = matchMedia('(width < 768px)');
const pages = document.querySelectorAll('.page');
const tabs = document.querySelectorAll('.site-tab');
const tools = document.getElementById('siteTools');
const strip = tools.parentElement;

let shown = null;

/** Keeps the tabs leading to their pages' addresses and the buttons in their place. */
export function initPageView() {
    onPageAddresses(() => tabs.forEach(tab => { tab.href = pageAddress(tab.dataset.goto); }));
    phone.addEventListener('change', placeTools);
}

/** Shows the page; the others keep their layout, so nothing is measured as 0, but are out of sight and reach. */
export function showPage(name) {
    shown = name;
    pages.forEach(page => { page.inert = page.dataset.page !== name; });
    tabs.forEach(tab => {
        if (tab.dataset.goto === name) tab.setAttribute('aria-current', 'page');
        else tab.removeAttribute('aria-current');
    });
    const { titleKey } = PAGES.find(page => page.name === name);
    document.title = titleKey ? `${t(titleKey)} · RailRadius` : 'RailRadius';
    placeTools();
}

function placeTools() {
    const home = phone.matches ? document.querySelector(`.page[data-page="${shown}"] .page-tools`) : strip;
    if (tools.parentElement !== home) home.append(tools);
}
