// Switching between the pages (#467): the tabs, Back and Forward, and the slide. The new page slides in over the old
// one in the order of the tabs, where the browser can do view transitions and the visitor hasn't switched animations
// off; else it just changes.
import { pageOf, slideDirection } from './pages.js';
import { pushPageAddress, restorePageAddress } from './page-address.js';
import { showPage } from './page-view.js';

// How much faster a running slide ends once another page is asked for: the next starts about 0.1 s after the click.
// Cutting it off would make the pages jump
const HURRY_RATE = 6;

const calm = matchMedia('(prefers-reduced-motion: reduce)');

let shown = null;
// The page asked for last, which a running switch goes on to
let wanted = null;
let switching = false;
let sliding = null;
let onShow = () => {};

/** Shows `first` and switches from then on; opened(name) runs each time a page has come to be shown. */
export function initPageSwitch(first, opened) {
    onShow = opened;
    wanted = first;
    reveal(first);
    // A real link: a new tab or window by a modified or middle click is the browser's
    document.addEventListener('click', event => {
        const tab = pressedTab(event);
        if (!tab || event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
        event.preventDefault();
        if (pageOf(location.pathname) !== tab.dataset.goto) pushPageAddress(tab.dataset.goto);
        goTo(tab.dataset.goto);
    });
    window.addEventListener('popstate', () => {
        // Also fired for a hash typed into the address, which stays
        if (pageOf(location.pathname) !== wanted) goTo(restorePageAddress());
    });
}

/**
 * The tab a click was meant for. While Chromium takes its pictures for a slide, a few frames after it starts, a mouse
 * click goes to the root element instead of to what is under it: then the tab is found by the click's place.
 */
function pressedTab({ target, clientX, clientY }) {
    if (target !== document.documentElement) return target.closest('.site-tab');
    return [...document.querySelectorAll('.site-tab')].find(tab => {
        const { left, right, top, bottom } = tab.getBoundingClientRect();
        return clientX >= left && clientX < right && clientY >= top && clientY < bottom;
    });
}

function reveal(name) {
    shown = name;
    showPage(name);
    onShow(name);
}

async function goTo(name) {
    wanted = name;
    if (switching) return;
    switching = true;
    try {
        while (shown !== wanted) await switchOnce();
    } finally {
        switching = false;
    }
}

/** Over once the wanted page is there, not once it rests, so that a further click is heard at once. */
async function switchOnce() {
    if (!document.startViewTransition || calm.matches) {
        reveal(wanted);
        return;
    }
    if (sliding) await hurry(sliding);
    const to = wanted;
    // Asked back while the last slide ended
    if (to === shown) return;
    document.documentElement.dataset.slide = slideDirection(shown, to);
    const transition = document.startViewTransition(() => reveal(to));
    sliding = transition;
    // Rejects where the browser skips the slide, as in a hidden tab
    transition.ready.catch(() => {});
    transition.finished.finally(() => {
        if (sliding === transition) sliding = null;
    });
    await transition.updateCallbackDone;
}

async function hurry(transition) {
    await transition.ready.catch(() => {});
    document.getAnimations()
        .filter(animation => animation.effect?.pseudoElement?.startsWith('::view-transition'))
        .forEach(animation => animation.updatePlaybackRate(HURRY_RATE));
    await transition.finished;
}
