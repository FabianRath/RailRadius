import { isUpdatingTimetables } from './server-status.js';
import {
    initMap, jumpToBounds, onEmptyMapClick, onStationClick, onUntimedLinesShown, setAreasVisible
} from './map.js';
import { closeStationDetails, endJourney, initStationDetails, openStationDetails } from './station-details.js';
import { initResultList, refreshResultList, renderIfStale } from './result-list.js';
import { initSearch, isStationTyped, prefillStation, setStation, settleStation } from './search.js';
import { applyQuery, initQueryForm } from './query-form.js';
import { calculate, getJourney, getStation, initReachability } from './reachability.js';
import { startBrowserEngine } from './browser-engine.js';
import { initDevAuth } from './dev-auth.js';
import { showStatus } from './util.js';
import { renderStaticIcons } from './icons.js';
import { initAbout } from './about.js';
import { applyInitialTheme, initThemeToggle } from './theme.js';
import { initIntroHint } from './intro-hint.js';
import { initClickHint } from './click-hint.js';
import { fetchCoverage, fetchRailTiles, fetchStation, fetchStationNames } from './api.js';
import { boundsOfCountries } from './country-bounds.js';
import { readDeepLink } from './deep-link.js';
import { applyInitialLanguage, initLanguagePicker } from './language.js';
import { getLanguage, t } from './i18n.js';
import { setStationNames, stationName } from './station-names.js';
import { initStationLabels } from './station-labels.js';
import { coveredHomeCountry, exampleStation, guessHomeCountry } from './home-country.js';
import { centreOf } from './region-rules.js';

let selectedStation = null;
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
await initMap('map', fetchRailTiles(), stopId => stationName(stopId, getStation(stopId)?.stopName));
// After the map, so the first view keeps the bandwidth
initStationLabels(stationNamesLoaded);
// The map's key (#247): the dashed line of the rail lines without timetable, shown only while one is in view
onUntimedLinesShown(shown => { document.getElementById('mapKey').hidden = !shown; });
initAbout();
initThemeToggle();
initLanguagePicker();
initStationDetails(renderIfStale);
initClickHint();
onStationClick(({ stopId }) => openStation(stopId));
onEmptyMapClick(closeStationDetails);
// Picked from the list, the station may be anywhere: the map moves to its journey
initResultList(stopId => openStation(stopId, true));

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

function selectStation(station) {
    selectedStation = station;
}

initIntroHint();
initSearch(selectStation);
initQueryForm(setAreasVisible);
initReachability(async () => (await settleStation(selectStation) ? selectedStation : null), showReached);

const deepLink = readDeepLink();
const linkedStation = deepLink ? fillFormFromLink(deepLink) : Promise.resolve(null);
Promise.all([linkedStation, homeCountry]).then(([station, home]) => {
    if (!station) prefillStation(exampleStation(home), selectStation);
});
// The form may be invalid (B52), so the link's search may not run
const searchedFromLink = linkedStation.then(station => station != null && calculate(station, true));
// A linked search fits the view to its results, so a late coverage reply must not jump away from them
Promise.all([coveredCountries, homeCountry, linkedStation, searchedFromLink])
    .then(([countries, home, station, searched]) => {
        const bounds = boundsOfCountries(home ? [home] : countries);
        if (bounds && !searched) jumpToBounds(bounds);
        // Most visitors pick a station after the engine is ready: it loads the linked station's region, else the
        // first view's
        startBrowserEngine(station ?? centreOf(bounds));
    });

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
    setStation(station, selectStation);
    return station;
}

initDevAuth(openAdminPanel, closeAdminPanel);
