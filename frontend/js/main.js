import { isUpdatingTimetables } from './server-status.js';
import { onEmptyMapClick, onStationClick, setAreasVisible } from './map-stations.js';
import {
    closeStationDetails, endJourney, initStationDetails, openStationDetails, sheetCover
} from './station-details.js';
import { initResultList, openListByItself, refreshResultList, renderIfStale } from './result-list.js';
import { initSearch, isStationTyped, prefillStation, setStation, settleStation } from './search.js';
import { applyQuery, initQueryForm } from './query-form.js';
import { calculate, getJourney, getStation, initReachability, shownStart } from './reachability.js';
import { initSearchFold } from './search-fold.js';
import { startBrowserEngine } from './browser-engine.js';
import { initDevAuth } from './dev-auth.js';
import { showStatus } from './util.js';
import { renderStaticIcons } from './icons.js';
import { pageOf } from './pages.js';
import { addPageButton, showPage } from './page-view.js';
import { addMapButton, initMap, jumpToBounds, onUntimedLinesShown } from './map.js';
import { initAbout } from './about.js';
import { applyInitialTheme, initThemeToggle } from './theme.js';
import { initIntroHint } from './intro-hint.js';
import { initClickHint } from './click-hint.js';
import {
    fetchCoverage, fetchLandscape, fetchNetworkGraph, fetchRailTiles, fetchStation, fetchStationNames
} from './api.js';
import { boundsOfCountries } from './country-bounds.js';
import { readDeepLink } from './deep-link.js';
import { applyInitialLanguage, initLanguagePicker } from './language.js';
import { getLanguage, t } from './i18n.js';
import { setStationNames, stationName } from './station-names.js';
import { initStationLabels } from './station-labels.js';
import { coveredHomeCountry, exampleStation, guessHomeCountry } from './home-country.js';
import { centreOf } from './region-rules.js';

// After this long without the map, results open as a list (#420); a map that comes later still shows them
const MAP_PATIENCE_MS = 20_000;

// The admin panel's module, loaded and set up at the first dev login
let adminPanel;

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
}

// Chained on the same load, so a logout during it still ends the login
function closeAdminPanel() {
    adminPanel?.then(admin => admin.hideAdminPanel());
}

const page = pageOf(location.pathname);
applyInitialLanguage();
showPage(page);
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
// The search's buttons sit on its map, which only that page loads
const addButton = page === 'search' ? addMapButton : addPageButton;
initAbout(addButton);
initThemeToggle(addButton);
initLanguagePicker(addButton);

async function openStation(stopId, fitMap = false) {
    try {
        await openStationDetails(getJourney(stopId), fitMap);
    } catch (error) {
        console.error('Journey request failed:', error);
        if (await isUpdatingTimetables()) return;
        showStatus('error', t('status.journeyFailed'));
    }
}

/** The stations reached so far, none when a search starts over: a journey of the last one must not stay beside it. */
function showReached(stations) {
    if (stations.size === 0) endJourney();
    refreshResultList(stations);
}

function startSearchPage() {
    initStationDetails(renderIfStale);
    initClickHint();
    // Picked from the list, the station may be anywhere: the map moves to its journey
    initResultList(stopId => openStation(stopId, true));
    initIntroHint();
    initSearch();
    initQueryForm(setAreasVisible);
    initSearchFold();
    initReachability(settleStation, showReached, sheetCover);
    initDevAuth(openAdminPanel, closeAdminPanel);

    const deepLink = readDeepLink();
    const linkedStation = deepLink ? fillFormFromLink(deepLink) : Promise.resolve(null);
    Promise.all([linkedStation, homeCountry]).then(([station, home]) => {
        if (!station) prefillStation(exampleStation(home));
    });
    // The form may be invalid (B52), so the link's search may not run
    const searchedFromLink = linkedStation.then(station => station != null && calculate(station, true));
    // Resolves once, when the page waits for the map no longer: it is there, it has failed, or the patience is over
    const mapAwaited = new Promise(waitOver => loadMap(waitOver));
    // A search fits the view to its results, so a late coverage reply must not jump away from them
    Promise.all([coveredCountries, homeCountry, linkedStation, searchedFromLink])
        .then(([countries, home, station]) => {
            const bounds = boundsOfCountries(home ? [home] : countries);
            if (bounds && !shownStart()) jumpToBounds(bounds);
            // After the map, so the first view keeps the bandwidth. Most visitors pick a station after the engine is
            // ready: it loads the region searched or linked, else the first view's
            mapAwaited.then(() => startBrowserEngine(shownStart() ?? station ?? centreOf(bounds)));
        });
}

/** The graph page's modules are loaded only for it; its data is asked for meanwhile. */
async function startGraphPage() {
    const graph = fetchNetworkGraph();
    // Caught by the page once its modules are there
    graph.catch(() => {});
    const { initGraphPage } = await import('./graph-page.js');
    initGraphPage(graph, stationNamesLoaded, homeCountry);
}

/** The landscape page's modules are loaded only for it; where its files lie is asked for meanwhile. */
async function startLandscapePage() {
    const files = fetchLandscape();
    // Caught by the page once its modules are there
    files.catch(() => {});
    const { initLandscapePage } = await import('./landscape-page.js');
    initLandscapePage(files, stationNamesLoaded);
}

/**
 * Loads the map beside the form, which works meanwhile; without a map the results show as a list (#420). waitOver() is
 * called when the patience is over, so that a map host that never answers holds back nothing for good, and again when
 * the map has loaded or failed.
 */
async function loadMap(waitOver) {
    const patience = setTimeout(() => {
        showWithoutMap();
        waitOver();
    }, MAP_PATIENCE_MS);
    try {
        await initMap('map', fetchRailTiles(), stopId => stationName(stopId, getStation(stopId)?.stopName));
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
    setStation(station);
    return station;
}

const PAGE_STARTS = { search: startSearchPage, landscape: startLandscapePage, graph: startGraphPage };
PAGE_STARTS[page]();
