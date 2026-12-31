import { isUpdatingTimetables } from './server-status.js';
import { onEmptyMapClick, onStationClick, setAreasVisible } from './map-stations.js';
import {
    closeStationDetails, endJourney, initStationDetails, openStationDetails, sheetCover
} from './station-details.js';
import {
    initResultList, openListByItself, redrawResultList, refreshResultList, renderIfStale
} from './result-list.js';
import { fillStation, initSearch, isStationTyped, prefillStation, setStation, settleStation } from './search.js';
import { applyQuery, initQueryForm } from './query-form.js';
import { MODES } from './query.js';
import {
    calculate, getJourney, getStation, initReachability, nameReached, searchSettled, shownStart
} from './reachability.js';
import { initSearchFold } from './search-fold.js';
import { engineSettled, startBrowserEngine } from './browser-engine.js';
import { initDevAuth } from './dev-auth.js';
import { showStatus } from './util.js';
import { renderStaticIcons } from './icons.js';
import { mayLoadAhead, pageOf } from './pages.js';
import { keepShownAddress } from './page-address.js';
import { initPageView } from './page-view.js';
import { initPageSwitch } from './page-switch.js';
import { carry } from './station-carry.js';
import { initMap, onUntimedLinesShown, showFirstView, whenMapIdle } from './map.js';
import { initAbout } from './about.js';
import { applyInitialTheme, initThemeToggle } from './theme.js';
import { initIntroHint } from './intro-hint.js';
import { initClickHint } from './click-hint.js';
import {
    fetchCoverage, fetchLandscape, fetchLandscapeHeights, fetchLandscapeStations, fetchNetworkGraph, fetchTiles,
    fetchStation, fetchStationNames
} from './api.js';
import { boundsOfCountries } from './country-bounds.js';
import { readDeepLink } from './deep-link.js';
import { applyInitialLanguage, initLanguagePicker } from './language.js';
import { getLanguage, t } from './i18n.js';
import {
    loadUntimedStationNames, setStationNames, stationName, untimedStationNamesSettled
} from './station-names.js';
import { initStationLabels } from './station-labels.js';
import { coveredHomeCountry, exampleStation, guessHomeCountry } from './home-country.js';
import { centreOf } from './region-rules.js';

// After this long without the map, results open as a list (#420); a map that comes later still shows them
const MAP_PATIENCE_MS = 20_000;
// A phone held either way, where nothing is loaded ahead
const PHONE_QUERY = '(width < 768px), (height < 500px)';

// The admin panel's module, loaded and set up at the first dev login
let adminPanel;
const startedPages = new Set();
// The graph's and the landscape's modules, once their pages are opened
let graphPage;
let landscapePage;
let graphRequest = null;

async function loadAdminPanel() {
    const admin = await import('./admin-panel.js');
    admin.initAdminPanel();
    return admin;
}

function openAdminPanel() {
    // A failed load is forgotten, so the next login tries again
    adminPanel ??= loadAdminPanel().catch(error => {
        adminPanel = undefined;
        throw error;
    });
    adminPanel.then(admin => admin.showAdminEntry());
    graphPage?.then(module => module.setAdmin(true));
}

// Chained on the same load, so a logout during it still ends the login
function closeAdminPanel() {
    adminPanel?.then(admin => admin.hideAdminPanel());
    graphPage?.then(module => module.setAdmin(false));
}

const firstPage = pageOf(location.pathname);
applyInitialLanguage();
isUpdatingTimetables();
// Small and needed for every name the page shows, so requested first; without it names stay as the feeds write them
const stationNamesLoaded = fetchStationNames(getLanguage())
    .then(setStationNames)
    .catch(error => console.warn('Station names stay as the timetables write them:', error));

renderStaticIcons();
// Requested alongside the map load; until it answers, the map shows the default view
const coveredCountries = fetchCoverage()
    .then(({ countries }) => countries)
    .catch(error => {
        console.error('Coverage request failed:', error);
        return [];
    });
const homeCountry = coveredCountries.then(countries => coveredHomeCountry(countries,
    guessHomeCountry(Intl.DateTimeFormat().resolvedOptions().timeZone, navigator.languages)));
applyInitialTheme();
initAbout();
initThemeToggle();
initLanguagePicker();

async function openStation(stopId, fitMap = false) {
    try {
        await openStationDetails(getJourney(stopId), fitMap);
    } catch (error) {
        console.error('Journey request failed:', error);
        if (await isUpdatingTimetables()) return;
        showStatus('error', t('status.journeyFailed'));
    }
}

/** The name above a hovered dot; of a station that came by number (#481) once it has loaded. */
function hoverName(stopId) {
    const station = getStation(stopId);
    if (station?.number === undefined || station.stopName !== undefined) {
        return stationName(stopId, station?.stopName);
    }
    return nameReached([station]).then(() => station.stopName && stationName(stopId, station.stopName));
}

/** The stations reached so far, none when a search starts over: a journey of the last one must not stay beside it. */
function showReached(stations) {
    if (stations.size === 0) endJourney();
    refreshResultList(stations);
}

/** The network reach also shows stations without timetable, whose names come only now (#297). */
function loadNamesOfMode(mode) {
    if (mode !== MODES.network) return;
    loadUntimedStationNames(() => fetchStationNames(getLanguage(), true)).then(redrawResultList);
}

/** `stationId` is that of a station which came along from another page, if the search opens at one. */
function startSearchPage(stationId) {
    initStationDetails(renderIfStale);
    initClickHint();
    // Picked from the list, the station may be anywhere: the map moves to its journey
    initResultList(stopId => openStation(stopId, true));
    initIntroHint(firstPage === 'search');
    initSearch();
    initQueryForm(setAreasVisible, loadNamesOfMode);
    initSearchFold();
    initReachability(settleStation, showReached, sheetCover);
    initDevAuth(openAdminPanel, closeAdminPanel);

    const deepLink = readDeepLink();
    let linkedStation = Promise.resolve(null);
    if (deepLink) linkedStation = fillFormFromLink(deepLink);
    else if (stationId) linkedStation = fillStation(stationId);
    Promise.all([linkedStation, homeCountry]).then(([station, home]) => {
        if (!station) prefillStation(exampleStation(home));
    });
    // The form may be invalid (B52), so the link's search may not run. A station that came along waits for Go
    const searchedFromLink = deepLink
        ? linkedStation.then(station => station != null && calculate(station, true))
        : Promise.resolve(false);
    // Resolves once, when the page waits for the map no longer: it is there, it has failed, or the patience is over
    const mapAwaited = new Promise(waitOver => loadMap(waitOver));
    const homeBounds = Promise.all([coveredCountries, homeCountry])
        .then(([countries, home]) => boundsOfCountries(home ? [home] : countries));
    // A search fits the view to its results, so the map waits for those of a link's search instead
    Promise.all([homeBounds, searchedFromLink]).then(([bounds]) => {
        if (!shownStart()) showFirstView(bounds);
    });
    // After the map, so the first view keeps the bandwidth. Most visitors pick a station after the engine is ready: it
    // loads the region searched or linked, else the first view's
    Promise.all([homeBounds, linkedStation, mapAwaited]).then(([bounds, station]) => {
        startBrowserEngine(shownStart() ?? station ?? centreOf(bounds));
        loadAhead();
    });
}

/** The pending /api/graph, asked once; again after a failure. */
function askGraph() {
    if (!graphRequest) {
        graphRequest = fetchNetworkGraph();
        // Also handles the failure until the page is there to show it
        graphRequest.catch(() => { graphRequest = null; });
    }
    return graphRequest;
}

/** The graph page's modules are loaded only for it; its data is asked for meanwhile. */
async function startGraphPage(stationId) {
    const graph = askGraph();
    graphPage = import('./graph-page.js');
    const { initGraphPage } = await graphPage;
    initGraphPage(graph, stationNamesLoaded, homeCountry, stationId);
}

/**
 * On a computer, the other pages' modules and data once the search has its first view and engine, so that a switch is
 * instant.
 */
async function loadAhead() {
    const phone = matchMedia(PHONE_QUERY).matches;
    if (!mayLoadAhead({ phone, saveData: navigator.connection?.saveData === true })) return;
    await engineSettled();
    await searchSettled();
    await whenMapIdle();
    askGraph();
    try {
        await Promise.all([import('./graph-page.js'), import('./landscape-page.js'), loadLandscapeAhead()]);
    } catch (error) {
        console.warn('The other pages are not loaded ahead:', error);
    }
}

/** Into the browser's cache, which keeps the files by their version: the coarse terrain and the stations. */
async function loadLandscapeAhead() {
    const files = await fetchLandscape();
    // Null while the server builds them
    if (!files) return;
    await Promise.all([fetchLandscapeHeights(files.coarse.path), fetchLandscapeStations(files.stations.path)]);
}

/** Starts a page the first time it is shown, and gives it the visitor's station as it comes along. */
function openPage(name) {
    const stationId = carry.arriving(name);
    if (!startedPages.has(name)) {
        startedPages.add(name);
        PAGE_ACTIONS[name].start(stationId);
    } else {
        PAGE_ACTIONS[name].showAgain(stationId);
    }
}

/** The landscape page's modules are loaded only for it; where its files lie is asked for meanwhile. */
async function startLandscapePage(stationId) {
    const files = fetchLandscape();
    // Caught by the page once its modules are there
    files.catch(() => {});
    landscapePage = import('./landscape-page.js');
    const { initLandscapePage } = await landscapePage;
    initLandscapePage(files, stationNamesLoaded, stationId);
}

/**
 * Loads the map beside the form, which works meanwhile; without a map the results show as a list (#420). waitOver() is
 * called when the patience is over, so that a map that never comes holds back nothing for good, and again when
 * the map has loaded or failed.
 */
async function loadMap(waitOver) {
    const patience = setTimeout(() => {
        showWithoutMap();
        waitOver();
    }, MAP_PATIENCE_MS);
    try {
        await initMap('map', { base: fetchTiles('base'), rail: fetchTiles('rail') }, hoverName);
        showWithMap();
    } catch (error) {
        console.error('The map did not load:', error);
        showWithoutMap();
    }
    clearTimeout(patience);
    waitOver();
}

function showWithoutMap() {
    document.getElementById('mapLoading').hidden = true;
    document.getElementById('mapNotice').hidden = false;
    openListByItself(true);
}

function showWithMap() {
    document.getElementById('mapLoading').hidden = true;
    document.getElementById('mapNotice').hidden = true;
    openListByItself(false);
    // After the map, so the first view keeps the bandwidth
    initStationLabels(stationNamesLoaded);
    // The map's key (#247): the dashed line of the rail lines without timetable, shown only while one is in view
    onUntimedLinesShown(shown => { document.getElementById('mapKey').hidden = !shown; });
    onStationClick(({ stopId }) => openStation(stopId));
    onEmptyMapClick(closeStationDetails);
}

/**
 * Fills the form with the search a shared link describes; answers its station, or null if it doesn't exist or the
 * visitor has typed another meanwhile.
 */
async function fillFormFromLink({ stationId, query }) {
    let station;
    try {
        station = await fetchStation(stationId);
    } catch (error) {
        console.error('Linked station lookup failed:', error);
        if (!await isUpdatingTimetables()) showStatus('error', t('status.linkedStationMissing'));
        return null;
    }
    if (isStationTyped()) return null;
    applyQuery(query);
    // The field, and the search that follows, name the station at once, also one without timetable
    await untimedStationNamesSettled();
    if (isStationTyped()) return null;
    setStation(station);
    return station;
}

// How each page starts, and what it does when it is shown again; `stationId` is null unless a station came along
const PAGE_ACTIONS = {
    search: {
        start: startSearchPage,
        showAgain: stationId => { if (stationId) fillStation(stationId); },
    },
    landscape: {
        start: startLandscapePage,
        showAgain: stationId => landscapePage.then(module => module.showLandscapeAgain(stationId)),
    },
    graph: {
        start: startGraphPage,
        showAgain: stationId => { if (stationId) graphPage.then(module => module.showGraphStation(stationId)); },
    },
};
keepShownAddress();
initPageView();
initPageSwitch(firstPage, openPage);
