// PROTOTYPE, never merge. The question: how does a visitor switch between Search, Landscape and Graph?
// Five answers on the real page, picked with ?variant=A to E; the shown page is ?page=landscape or ?page=graph.
// The two new pages open from finished files (build.mjs) instead of being computed on every load.
import { findStations } from '../js/network-graph-rules.js';
import { LEVELS } from '../js/landscape-field.js';
import { onMap } from '../js/map-loading.js';
import { shownStart } from '../js/reachability.js';
import { chosenStation } from '../js/search.js';
import { fmtNumber, t } from '../js/i18n.js';
import { icon } from '../js/icons.js';
import { escapeHtml, fmtChanges, normalized } from '../js/util.js';
import { say } from './texts.js';
import { openLandscape, prefetchLandscape } from './landscape-view.js';
import { initGraph, nodeOf, openGraph, prefetchGraph, setDepth, showStation, showWhole } from './graph-view.js';
import { VARIANTS } from './variants.js';

export const PAGES = ['search', 'landscape', 'graph'];
const SUGGESTIONS = 12;
const PREFETCH_DELAY_MS = 1500;
// The landscape flies to a station that came along once its page lies still (the slide in pages.css)
const SLIDE_MS = 400;

const app = document.querySelector('.app');
const main = document.querySelector('.board-main');
const searchBar = document.querySelector('.board-bar');
const brand = document.querySelector('.board-brand');
const tagline = document.querySelector('.board-tagline');
const bars = { search: searchBar };
const views = {};

const params = new URLSearchParams(location.search);
const variantKey = VARIANTS[params.get('variant')] ? params.get('variant') : 'A';
const variant = VARIANTS[variantKey];
let page = PAGES.includes(params.get('page')) ? params.get('page') : 'search';
// The page asked for last; a running switch goes on to it
let wanted = page;
let switching = false;
// Whether the visitor chose the station in the search form, rather than the page its example
let isStationChosen = false;
// The station each page was last opened at, so that coming back leaves its view alone
const openedAt = {};

/** What a variant gets to work with. */
const shell = {
    app, main, brand, bars, views,
    page: () => page,
    goTo,
    say,
    /** A link to a page: a real URL, so it can be opened in a new tab and shared. */
    link(name, className, html) {
        const link = document.createElement('a');
        link.className = className;
        link.href = urlOf(name);
        link.dataset.goto = name;
        link.innerHTML = html;
        link.addEventListener('click', event => {
            if (event.ctrlKey || event.metaKey || event.shiftKey) return;
            event.preventDefault();
            goTo(name);
        });
        return link;
    },
    pictureOf: name => `prototype/thumbs/${name}.jpg`,
    /** Puts the language, theme and about buttons into `home`; on a phone they float over the map in every variant. */
    addTools(home) {
        const tools = document.createElement('div');
        tools.className = 'pp-tools maplibregl-ctrl-group';
        const move = () => tools.append(...['languagePicker', 'themeToggle', 'aboutOpen']
            .map(id => document.getElementById(id)));
        move();
        // The page puts them on its map once that is drawn
        onMap(() => setTimeout(move));
        (matchMedia('(width < 768px)').matches ? main : home).append(tools);
    },
};

function urlOf(name) {
    const url = new URL(location.href);
    url.searchParams.set('variant', variantKey);
    if (name === 'search') url.searchParams.delete('page');
    else url.searchParams.set('page', name);
    return url.pathname + url.search.replaceAll('%3A', ':');
}

async function goTo(name, { push = true } = {}) {
    if (name === wanted) return;
    wanted = name;
    if (push) history.pushState(null, '', urlOf(name));
    if (switching) return;
    switching = true;
    try {
        while (page !== wanted) {
            const to = wanted;
            if (variant.move) await variant.move(page, to, () => reveal(to));
            else reveal(to);
        }
    } finally {
        switching = false;
        wanted = page;
    }
}

/** The visitor's station if the page has not been opened at it yet, else null. */
function stationFor(name) {
    const station = variant.carries && (isStationChosen || shownStart()) ? chosenStation() : null;
    if (!station || station.id === openedAt[name]) return null;
    openedAt[name] = station.id;
    return station;
}

/** A station picked on the landscape or the graph. */
function pick(name, station) {
    openedAt[name] = station.id;
    if (!variant.picked) return;
    isStationChosen = true;
    // The folded form (phones) names the search that ran, so it opens to show the new station
    if (chosenStation()?.id !== station.id) searchBar.classList.remove('is-folded');
    variant.picked(station);
}

async function showLandscape() {
    const station = stationFor('landscape');
    const view = await openLandscape(views.landscape.querySelector('.pp-map'));
    if (!station) return;
    // One without live trains has no mountain
    const here = view.stations.find(({ id }) => id === station.id);
    shell.fields.landscape.input.value = here?.name ?? '';
    if (here) setTimeout(() => view.flyTo(here), SLIDE_MS);
}

/** Shows the page and starts its view; the view's own loading goes on behind its picture. */
function reveal(name) {
    page = name;
    document.body.dataset.page = name;
    bars[name].prepend(brand);
    document.title = name === 'search' ? 'RailRadius' : `${say(name)} · RailRadius`;
    document.querySelectorAll('[data-goto]').forEach(link => {
        link.href = urlOf(link.dataset.goto);
        if (link.dataset.goto === name) link.setAttribute('aria-current', 'page');
        else link.removeAttribute('aria-current');
    });
    if (tagline) tagline.textContent = say(`${name}Hint`);
    variant.shown?.(name);
    if (name === 'landscape') return showLandscape();
    if (name === 'graph') return openGraph(stationFor('graph')?.id);
    return undefined;
}

function buildViews() {
    main.insertAdjacentHTML('beforeend', `
        <section class="pp-view" data-view-of="landscape" aria-label="${say('landscape')}">
            <img class="pp-poster" src="${shell.pictureOf('landscape')}" alt="">
            <div class="pp-map"></div>
            <div class="pp-scale"><span class="board-label">${say('trainsPerDay')}</span>
                <ol>${LEVELS.map((level, index) => `<li><span class="landscape-swatch-${index}"></span>${level}${
                    index === LEVELS.length - 1 ? '+' : ''}</li>`).join('')}</ol></div>
        </section>
        <section class="pp-view" data-view-of="graph" aria-label="${say('graph')}">
            <canvas class="network-graph-canvas"></canvas>
            <ul class="pp-legend"></ul>
            <div class="pp-caption" role="status"></div>
        </section>`);
    main.querySelectorAll('.pp-view').forEach(view => { views[view.dataset.viewOf] = view; });
}

const stationField = `
    <div class="board-field board-from">
        <label class="board-label">${say('findStation')}</label>
        <div class="board-from-row">
            <span class="board-from-icon">${icon('search')}</span>
            <input type="text" class="board-value station-search-input" autocomplete="off" maxlength="100"
                   aria-label="${say('findStation')}" placeholder="${t('board.searchPlaceholder')}">
        </div>
        <div class="station-results"></div>
    </div>`;

function buildBar(name, cells) {
    const bar = document.createElement('header');
    bar.className = `board-bar pp-bar pp-bar-${name}`;
    bar.innerHTML = cells;
    searchBar.after(bar);
    bars[name] = bar;
    return bar;
}

const countCell = '<div class="board-count pp-count"><span class="board-count-row"><b class="board-digits"></b>'
    + `<span class="board-count-unit">${say('stations')}</span></span></div>`;

function buildLandscapeBar() {
    const bar = buildBar('landscape', `${stationField}
        <label class="board-field pp-height"><span class="board-label">${say('height')}</span>
            <input type="range" min="0" max="3" step="0.1" value="1"></label>
        ${countCell}
        <button type="button" class="board-go">${say('wholeMap')}</button>`);
    const view = () => openLandscape(views.landscape.querySelector('.pp-map'));
    prefetchLandscapeNames(bar, view);
    bar.querySelector('[type="range"]').addEventListener('input', async event =>
        (await view()).setHeight(Number(event.target.value)));
    bar.querySelector('.board-go').addEventListener('click', async () => {
        bar.querySelector('.station-search-input').value = '';
        (await view()).showHome();
    });
}

function prefetchLandscapeNames(bar, view) {
    initStationField(bar, async () => {
        const { stations } = await prefetchLandscape();
        return { stations, weights: stations.map(station => station.trainsPerDay),
            detail: station => say('trains')(fmtNumber(Math.round(station.trainsPerDay))) };
    }, async station => {
        pick('landscape', station);
        (await view()).flyTo(station);
    });
}

function buildGraphBar() {
    const bar = buildBar('graph', `${stationField}
        <div class="board-field board-changes"><span class="board-label">${say('linksAway')}</span>
            <div class="stepper"><button type="button" class="stepper-btn" data-step="-1">−</button>
                <input type="number" class="stepper-value" value="3" min="1" max="99">
                <button type="button" class="stepper-btn" data-step="1">+</button></div></div>
        ${countCell}
        <button type="button" class="board-go">${say('wholeNetwork')}</button>`);
    const depth = bar.querySelector('.stepper-value');
    const applyDepth = links => {
        depth.value = Math.max(1, Math.min(99, links || 1));
        setDepth(Number(depth.value));
    };
    bar.querySelectorAll('[data-step]').forEach(button =>
        button.addEventListener('click', () => applyDepth(Number(depth.value) + Number(button.dataset.step))));
    depth.addEventListener('change', () => applyDepth(Number(depth.value)));
    bar.querySelector('.board-go').addEventListener('click', showWhole);
    initStationField(bar, async () => {
        const { stations, degrees } = await prefetchGraph();
        return { stations, weights: degrees,
            detail: (station, node) => say('linked')(fmtNumber(degrees[node])) };
    }, station => {
        pick('graph', station);
        showStation(nodeOf(station.id));
    });
    initGraph(views.graph, (station, count) => {
        bar.querySelector('.board-digits').textContent = fmtNumber(count);
        bar.querySelector('.station-search-input').value = station?.name ?? '';
        if (station) pick('graph', station);
    });
}

/** Suggestions under a page's station field, best first; a click or Enter picks one. */
function initStationField(bar, source, pick) {
    const input = bar.querySelector('.station-search-input');
    const results = bar.querySelector('.station-results');
    let known = null;
    async function hits() {
        if (!known) {
            const loaded = await source();
            known = { ...loaded, folded: loaded.stations.map(station => normalized(station.name)) };
        }
        return findStations(known.folded, known.weights, input.value, SUGGESTIONS);
    }
    function take(node) {
        results.replaceChildren();
        input.value = known.stations[node].name;
        input.blur();
        pick(known.stations[node]);
    }
    input.addEventListener('focus', () => input.select());
    input.addEventListener('input', async () => {
        const nodes = await hits();
        results.innerHTML = nodes.map(node => `<div class="station-item" data-node="${node}">
            <div class="station-name">${escapeHtml(known.stations[node].name)}</div>
            <div class="station-id">${escapeHtml(known.detail(known.stations[node], node))}</div></div>`).join('')
            || (input.value.trim() ? `<div class="no-results">${say('noStation')}</div>` : '');
    });
    input.addEventListener('keydown', async event => {
        if (event.key === 'Escape') results.replaceChildren();
        if (event.key !== 'Enter') return;
        const [best] = await hits();
        if (best !== undefined) take(best);
    });
    results.addEventListener('click', event => {
        const item = event.target.closest('.station-item');
        if (item) take(Number(item.dataset.node));
    });
    document.addEventListener('pointerdown', event => {
        if (!bar.querySelector('.board-from').contains(event.target)) results.replaceChildren();
    });
    shell.fields ??= {};
    shell.fields[bars.landscape === bar ? 'landscape' : 'graph'] = { input };
}

/**
 * Phones only (#404): once a search runs, the form folds into one line, so that a navigation can be judged beside a map
 * instead of beside a form. A tap opens it again.
 */
function initFolding() {
    const summary = document.createElement('button');
    summary.type = 'button';
    summary.className = 'pp-summary';
    summary.setAttribute('aria-label', say('edit'));
    searchBar.append(summary);
    // Pressable once the search has reached a station, which a linked search may have before this runs
    const count = document.getElementById('resultsSection');
    const text = id => document.getElementById(id).value;
    function fold() {
        if (count.disabled) return;
        const changes = Number(text('transferInput'));
        const hours = text('maxJourneyTime');
        summary.innerHTML = `<b>${escapeHtml(text('searchInput'))}</b><small>${fmtChanges(changes)}`
            + `${hours ? ` · ${hours} h` : ''}</small>`;
        searchBar.classList.add('is-folded');
    }
    new MutationObserver(fold).observe(count, { attributeFilter: ['disabled'] });
    fold();
    summary.addEventListener('click', () => searchBar.classList.remove('is-folded'));
}

/** The prototype's own bar, not part of any design: ‹ variant ›. */
function buildBand() {
    const keys = Object.keys(VARIANTS);
    const step = by => keys[(keys.indexOf(variantKey) + by + keys.length) % keys.length];
    const show = key => {
        const url = new URL(location.href);
        url.searchParams.set('variant', key);
        location.assign(url.pathname + url.search.replaceAll('%3A', ':'));
    };
    const band = document.createElement('div');
    band.className = 'pp-band';
    band.innerHTML = '<button type="button" aria-label="Previous variant">‹</button>'
        + `<b>${variantKey} · ${variant.name}</b><button type="button" aria-label="Next variant">›</button>`
        + `<span>${variant.idea}</span><button type="button" class="pp-band-hide">Hide this bar</button>`;
    const [previous, next, hide] = band.querySelectorAll('button');
    previous.addEventListener('click', () => show(step(-1)));
    next.addEventListener('click', () => show(step(1)));
    hide.addEventListener('click', () => band.remove());
    document.addEventListener('keydown', event => {
        if (document.activeElement !== document.body || event.ctrlKey || event.altKey) return;
        if (event.key === 'ArrowLeft') show(step(-1));
        if (event.key === 'ArrowRight') show(step(1));
    });
    document.body.prepend(band);
}

document.getElementById('searchInput').addEventListener('input', () => { isStationChosen = true; });
document.body.dataset.variant = variantKey;
document.body.dataset.page = page;
buildViews();
buildLandscapeBar();
buildGraphBar();
initFolding();
variant.build(shell);
if (params.get('band') !== '0') buildBand();
reveal(page);
window.addEventListener('popstate', () => {
    const wanted = new URLSearchParams(location.search).get('page');
    goTo(PAGES.includes(wanted) ? wanted : 'search', { push: false });
});

prefetchLandscape().then(({ stations }) => {
    bars.landscape.querySelector('.board-digits').textContent = fmtNumber(stations.length);
}).catch(error => console.error('Landscape files missing, run frontend/prototype/build.mjs:', error));
// Behind the first view: the other pages' data, and on a computer the finished 3D view too, so a switch is instant
onMap(() => setTimeout(() => {
    prefetchGraph();
    if (matchMedia('(width >= 768px)').matches) openLandscape(views.landscape.querySelector('.pp-map'));
}, PREFETCH_DELAY_MS));
