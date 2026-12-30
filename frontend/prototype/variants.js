// PROTOTYPE: the five navigations. Each builds its own elements from the shell of pages.js:
//   build(shell)            puts the navigation on the page
//   move(from, to, show)    optional: how the switch looks; show() changes the page
//   picked(station)         optional: a station was picked on the landscape or graph
//   carries                 whether the landscape and graph open at the station the visitor searched or picked
import { icon } from '../js/icons.js';
import { chosenStation, setStation } from '../js/search.js';
import { initDropdown } from '../js/dropdown.js';
import { pageMap } from '../js/map.js';
import { openLandscape } from './landscape-view.js';
import { morph, nodeOf, openGraph, prefetchGraph } from './graph-view.js';

const NAMES = ['search', 'landscape', 'graph'];
// Drawn for this prototype in Lucide's manner: a magnifier, two peaks, three linked dots
const SIGNS = {
    search: icon('search'),
    landscape: '<svg class="icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" '
        + 'stroke-linecap="round" stroke-linejoin="round"><path d="m2 20 7-14 5 9 2-3 6 8Z"/></svg>',
    graph: '<svg class="icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" '
        + 'stroke-linecap="round" stroke-linejoin="round"><circle cx="5" cy="6" r="3"/><circle cx="19" cy="9" r="3"/>'
        + '<circle cx="9" cy="19" r="3"/><path d="m8 7 8 1.5M6 9l2 7M17 11.3l-6 5.7"/></svg>',
};
const calm = () => matchMedia('(prefers-reduced-motion: reduce)').matches;

function navigation(shell, className) {
    const nav = document.createElement('nav');
    nav.className = className;
    nav.setAttribute('aria-label', shell.say('views'));
    return nav;
}

// A slide that still runs when the next page is asked for ends this much faster: the next one starts about 0.1 s after the click
const HURRY = 6;
let sliding = null;

/** Brings the running slide to its end quickly: cutting it off would make the pages jump. */
async function hurryOn() {
    if (!sliding) return;
    await sliding.ready.catch(() => {});
    document.getAnimations()
        .filter(animation => animation.effect?.pseudoElement?.startsWith('::view-transition'))
        .forEach(animation => animation.updatePlaybackRate(HURRY));
    await sliding.finished;
}

/** Slides the pages past each other, in the order of the navigation. Over once the new page is there, not once it rests. */
async function slide(from, to, show) {
    if (!document.startViewTransition || calm()) {
        show();
        return;
    }
    await hurryOn();
    document.documentElement.dataset.unfolds = NAMES.indexOf(to) > NAMES.indexOf(from) ? 'left' : 'right';
    // Not awaited inside: a view that still loads shows its picture meanwhile
    const transition = document.startViewTransition(() => { show(); });
    sliding = transition;
    transition.finished.finally(() => { if (sliding === transition) sliding = null; });
    await transition.updateCallbackDone;
}

/** The station is then ready in the search form too. */
function fillSearch({ id, name, country, longitude, latitude }) {
    if (chosenStation()?.id !== id) setStation({ id, name, country, longitude, latitude });
}

const picture = (shell, name) => `<img src="${shell.pictureOf(name)}" alt="">`;

/* A: a masthead over the page, as a newspaper names its sections */
const masthead = {
    name: 'Masthead',
    idea: 'Sections in a strip on top. Switching slides like turning a page, and your station comes along.',
    move: slide,
    picked: fillSearch,
    carries: true,
    build(shell) {
        const nav = navigation(shell, 'pp-mast');
        nav.append(shell.brand.querySelector('.board-wordmark'));
        const tabs = document.createElement('div');
        tabs.className = 'pp-mast-tabs';
        tabs.append(...NAMES.map(name => {
            const tab = shell.link(name, 'pp-mast-tab', shell.say(name));
            tab.dataset.label = shell.say(name);
            return tab;
        }));
        nav.append(tabs);
        shell.addTools(nav);
        shell.app.before(nav);
    },
};

/* B: the wordmark's cell opens the pages, and takes no room of its own */
const titleMenu = {
    name: 'Title menu',
    idea: 'The logo cell opens the three pages with pictures. No extra room, one more click.',
    build(shell) {
        const { brand } = shell;
        const toggle = document.createElement('button');
        toggle.type = 'button';
        toggle.className = 'pp-title';
        toggle.setAttribute('aria-expanded', 'false');
        const current = document.createElement('span');
        current.className = 'pp-title-page';
        toggle.append(brand.querySelector('.board-wordmark'), current);
        const menu = navigation(shell, 'pp-menu');
        menu.hidden = true;
        menu.append(...NAMES.map(name => shell.link(name, 'pp-menu-item', `${picture(shell, name)}
            <b>${shell.say(name)}</b><span>${shell.say(`${name}Hint`)}</span>`)));
        shell.addTools(menu);
        brand.replaceChildren(toggle, menu);
        const setOpen = initDropdown(brand, toggle, menu);
        menu.addEventListener('click', event => {
            if (event.target.closest('[data-goto]')) setOpen(false);
        });
        this.shown = name => { current.innerHTML = `${shell.say(name)} <span class="board-caret">▾</span>`; };
    },
};

/* C: a rail of index tabs at the left edge, a tab bar under the thumb on phones */
const rail = {
    name: 'Index rail',
    idea: 'Tabs down the left edge; on phones a tab bar at the bottom.',
    build(shell) {
        const nav = navigation(shell, 'pp-rail');
        nav.innerHTML = '<div class="pp-rail-mark" aria-hidden="true">Rail<span>radius</span></div>';
        nav.append(...NAMES.map(name =>
            shell.link(name, 'pp-rail-tab', `${SIGNS[name]}<span>${shell.say(name)}</span>`)));
        shell.addTools(nav);
        shell.app.before(nav);
    },
};

/* D: three pictures of the same network on the map itself. Place and station come along, the view turns into the other */
const projections = {
    name: 'One map, three projections',
    idea: 'Pictures on the map. The place and the station come along: the map tilts, or its stations fly.',
    build(shell) {
        this.shell = shell;
        const nav = navigation(shell, 'pp-plates');
        nav.append(...NAMES.map(name =>
            shell.link(name, 'pp-plate', `${picture(shell, name)}<span>${shell.say(name)}</span>`)));
        shell.main.append(nav);
        shell.addTools(shell.main);
    },
    picked: fillSearch,
    async move(from, to, show) {
        const { views } = this.shell;
        const station = chosenStation();
        const landscape = () => openLandscape(views.landscape.querySelector('.pp-map'));
        const flat = pageMap();
        if (!flat || calm()) {
            await show();
            return;
        }
        const cameraOf = map => ({ center: map.getCenter(), zoom: map.getZoom() });
        // Leaving: the graph's stations fly back to the map, the landscape lies down
        if (from === 'graph') {
            await prefetchGraph();
            await morph(place => flat.project([place.longitude, place.latitude]), true);
        }
        if (from === 'landscape') {
            const { map } = await landscape();
            await turned(map, { pitch: 0, bearing: 0, duration: 600 });
            flat.jumpTo(cameraOf(map));
        }
        if (to === 'search') {
            await show();
        } else if (to === 'landscape') {
            const { map } = await landscape();
            map.jumpTo({ ...cameraOf(flat), pitch: 0, bearing: 0 });
            await show();
            map.easeTo({ pitch: 55, bearing: -12, duration: 1100 });
        } else {
            await openGraph();
            await show();
            await morph(place => flat.project([place.longitude, place.latitude]));
            const node = station ? nodeOf(station.id) : -1;
            this.shell.fields.graph.input.value = node < 0 ? '' : station.name;
        }
        if (to === 'landscape') this.shell.fields.landscape.input.value = station?.name ?? '';
    },
};

function turned(map, camera) {
    return new Promise(resolve => {
        map.once('moveend', resolve);
        map.easeTo(camera);
    });
}

/* E: the pages lie side by side like a folding map; the closed ones show their edge */
const folds = {
    name: 'Folding map',
    idea: 'Pages lie side by side; the closed ones show a strip of themselves. A click unfolds one.',
    move: slide,
    build(shell) {
        for (const name of NAMES) {
            const fold = shell.link(name, `pp-fold pp-fold-${name}`, `${picture(shell, name)}
                <span>${shell.say(name)}</span>`);
            document.body.append(fold);
        }
        shell.addTools(shell.main);
    },
};

export const VARIANTS = { A: masthead, B: titleMenu, C: rail, D: projections, E: folds };
