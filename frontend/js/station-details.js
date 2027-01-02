// The selected station's journey, in its own column beside the map so it never covers the route drawn on it (F22).
// The column also holds the list of reached stations (#252, result-list.js); a station picked there, or on the map
// while the list is open, shows a back button that returns to the list as it was left.
// On phones (#404) the list and the journey are pages over the whole screen, which the class is-page marks; a station
// opens as a card at the foot of the map, which shows the whole journey, and its button leads to the journey's page.
// The class is set at any width, only the phone's styles heed it.
import {
    changesText, countryBadgeHtml, durationText, escapeHtml, fmtGtfsClock, hasCoordinates, transferLevel,
    untimedBadgeHtml
} from './util.js';
import { icon } from './icons.js';
import { fitToPoints } from './map.js';
import { clearJourney, markStation, showJourney } from './map-stations.js';
import { journeyRoute } from './journey.js';
import { getStation, keyOfStop, shownHorizon, shownWithTimes } from './reachability.js';
import {
    hasEstimatedDays, runningDaysText, showsTrainDays, trainDaysText
} from './running-days.js';
import { frequencyText } from './frequency.js';
import { t } from './i18n.js';
import { localStationName, stationName } from './station-names.js';
import { dismissClickHint } from './click-hint.js';
import { trainTitle } from './train-title.js';
import { followPanel, initPanelHistory } from './panel-history.js';
import { VIEWS } from './panel-steps.js';

const panel = document.getElementById('stationDetails');
const eyebrow = document.getElementById('stationDetailsEyebrow');
const body = document.getElementById('stationDetailsBody');
const list = document.getElementById('resultList');
const backButton = document.getElementById('stationDetailsBack');
const closeButton = document.getElementById('stationDetailsClose');
const mapButton = document.getElementById('stationDetailsMap');
const pageButton = document.getElementById('stationDetailsPage');
// Where the list was scrolled to: a hidden element forgets it
let listScrollTop = 0;
let shownStation = null;
// The journey picked last, while it loads: closing the column, the list or a new search drops it, so a late answer
// can't replace what the visitor has opened since
let awaitedJourney = null;
let beforeListShown = () => {};

/** beforeListShown runs each time the list is about to show, so it can catch up on what changed while hidden. */
export function initStationDetails(onListShowing) {
    beforeListShown = onListShowing;
    backButton.addEventListener('click', showStationList);
    closeButton.addEventListener('click', closeStationDetails);
    mapButton.addEventListener('click', () => (isListShown() ? closeStationDetails() : showCard()));
    pageButton.addEventListener('click', showJourneyPage);
    initPanelHistory(showView);
    // The map's credits stay above the card
    new ResizeObserver(() => panel.parentElement.style.setProperty('--card-height', `${sheetCover()}px`))
        .observe(panel);
    document.addEventListener('keydown', e => {
        // Not while another page is shown, whose Escape this is not
        if (e.key !== 'Escape' || document.querySelector('dialog[open]') || panel.closest('[inert]')) return;
        closeStationDetails();
    });
}

/**
 * Shows the journey (a promise of its station) once it has loaded, unless another one was picked or the wait for it
 * ended meanwhile. Fails if it doesn't load, but not for a journey nobody waits for any more.
 */
export async function openStationDetails(journey, fitMap = false) {
    awaitedJourney = journey;
    let station;
    try {
        station = await journey;
    } catch (error) {
        if (awaitedJourney !== journey) return;
        throw error;
    }
    if (awaitedJourney === journey) showStationDetails(station, fitMap);
}

/**
 * Lists the journey in the journey column and draws it on the map, hiding all stations not on it. With fitMap the
 * map moves to the journey, beside the column; above a phone's card it always does.
 */
function showStationDetails(station, fitMap) {
    const fromList = isListShown() || !backButton.hidden;
    if (isListShown()) listScrollTop = list.scrollTop;
    fillColumn(t('journey.eyebrow'), t('journey.panel'), t('journey.close'), false);
    backButton.hidden = !fromList;
    body.innerHTML = stationDetailsHtml(station);
    body.scrollTop = 0;
    closeButton.focus();
    dismissClickHint();
    shownStation = station;
    const route = journeyRoute(station, stopCoordinates);
    showJourney({ ...route, stopIds: route.stopIds.map(keyOfStop) });
    markStation(keyOfStop(station.stopId));
    if (fitMap || sheetCover() > 0) fitToPoints(journeyPoints(station, route), panelCover());
    followPanel(VIEWS.card);
}

/** The shown journey as a page over the whole screen of a phone. */
function showJourneyPage() {
    panel.classList.add('is-page');
    body.scrollTop = 0;
    mapButton.focus();
    followPanel(VIEWS.journey);
}

/** From the journey's page back to the map with its card. */
function showCard() {
    panel.classList.remove('is-page');
    body.scrollTop = 0;
    pageButton.focus();
    followPanel(VIEWS.card);
}

/** Shows what Back or Forward leads to: a view of the panel as far as its station is still known, null for none. */
function showView(view) {
    if (view === null) closeStationDetails();
    else if (view === VIEWS.list) {
        if (!isListShown()) showStationList();
    } else if (shownStation) {
        if (body.hidden) showStationDetails(shownStation, true);
        if (view === VIEWS.journey) showJourneyPage();
        else showCard();
    }
}

/** Shows the list of reached stations in the column, scrolled to where it was left, without a journey on the map. */
export function showStationList() {
    awaitedJourney = null;
    beforeListShown();
    fillColumn(t('resultList.title'), t('resultList.title'), t('resultList.close'), true);
    backButton.hidden = true;
    list.scrollTop = listScrollTop;
    clearJourney();
    const shownRow = shownStation
        && list.querySelector(`[data-id="${CSS.escape(keyOfStop(shownStation.stopId))}"]`);
    (shownRow || closeButton).focus({ preventScroll: true });
    followPanel(VIEWS.list);
}

export function isListShown() {
    return !panel.hidden && !list.hidden;
}

/** Whether the column shows, with a journey or the list. */
export function isColumnShown() {
    return !panel.hidden;
}

function fillColumn(eyebrowText, label, closeLabel, listView) {
    eyebrow.textContent = eyebrowText;
    panel.setAttribute('aria-label', label);
    closeButton.setAttribute('aria-label', closeLabel);
    list.hidden = !listView;
    body.hidden = listView;
    panel.classList.toggle('is-page', listView);
    panel.hidden = false;
}

/** Every stop on the way is a reachable station itself, so its coordinates come from the results. */
function stopCoordinates(stopId) {
    const station = getStation(stopId);
    return station && hasCoordinates(station.latitude, station.longitude)
        ? [station.longitude, station.latitude] : null;
}

/** The journey's lines, or the station alone when none could be drawn. */
function journeyPoints(station, route) {
    const points = route.lines.flatMap(line => line.coordinates);
    if (points.length > 0) return points;
    const own = stopCoordinates(station.stopId);
    return own ? [own] : [];
}

/** How far a phone's card covers the map now; 0 without one, as beside the map. */
export function sheetCover() {
    return panel.hidden ? 0 : panelCover().bottom ?? 0;
}

/** How far the column covers the map: its right edge beside the map, its foot as a card on phones. */
function panelCover() {
    const panelRect = panel.getBoundingClientRect();
    const mapRect = panel.parentElement.getBoundingClientRect();
    return panelRect.top > mapRect.top ? { bottom: panelRect.height } : { right: panelRect.width };
}

/** Ends the shown or awaited journey, whose results are gone; an open list stays and shows the next search's. */
export function endJourney() {
    awaitedJourney = null;
    listScrollTop = 0;
    if (!isListShown()) closeStationDetails();
}

export function closeStationDetails() {
    awaitedJourney = null;
    if (panel.hidden) return;
    panel.hidden = true;
    backButton.hidden = true;
    shownStation = null;
    clearJourney();
    followPanel(null);
}

function stationDetailsHtml(station) {
    return summaryHtml(station)
        + trainsHtml(station)
        + networkReachHtml()
        + runningDaysHtml(station)
        + tripsLikeThisHtml(station)
        + estimatedHtml(station)
        + roundTripHtml(station)
        + journeyHtml(station);
}

function summaryHtml(station) {
    const trainLegs = (station.legs ?? []).filter(leg => leg.type === 'TRAIN');
    const times = trainLegs.length && trainLegs[0].departureTime
        ? `${fmtGtfsClock(trainLegs[0].departureTime)} – ${fmtGtfsClock(trainLegs.at(-1).arrivalTime)}` : '';
    const meta = [times, durationText(station.totalDurationMinutes), changesText(station.transfers)]
        .filter(Boolean).join(' · ');
    return '<div class="journey-summary">'
        + `<div class="journey-dest">${escapeHtml(stationName(station.stopId, station.stopName))}`
        + `${countryBadgeHtml(station.country)}</div>`
        + localNameHtml(station.stopId, station.stopName)
        + (meta ? `<div class="journey-meta">${escapeHtml(meta)}</div>` : '')
        + '</div>';
}

/** The journey's trains in one row, for a phone's card. */
function trainsHtml(station) {
    const trains = (station.legs ?? []).filter(leg => leg.type === 'TRAIN');
    return `<div class="journey-trains">${trains.map(trainBadgeHtml).join(icon('chevron-right'))}</div>`;
}

/** The network reach's journey has lines, not trains with times (#281): it shows where the tracks connect. */
function networkReachHtml() {
    return shownWithTimes() ? '' : noteHtml('info', t('journey.networkReach'));
}

/**
 * Over the next 4 weeks the search compares the trains' exact days (#274); over the whole timetable it compares them by
 * weekday and 6-week period only, so a journey can pass whose trains never all run on one date (B33).
 */
function runningDaysHtml(station) {
    if (station.hasCommonDay === false) {
        return noteHtml('triangle-alert', noCommonDayText(station.legs));
    }
    if (!station.runningDays) return '';
    const text = runningDaysText(station.runningDays, hasEstimatedDays(station), shownHorizon());
    return noteHtml('calendar', text);
}

/** How often a trip like this can be made (#421): the journey is one of them, with its own days in the line above. */
function tripsLikeThisHtml(station) {
    const often = frequencyText(getStation(station.stopId) ?? {});
    if (!often) return '';
    return noteHtml('repeat', t('journey.tripsLikeThis', { often }), t('journey.tripsLikeThisTitle'));
}

/** Points to each train's days where they are listed: the train after which no common day is left is marked. */
function noCommonDayText(legs) {
    return legs?.some(leg => leg.runningDays) ? t('journey.noCommonDayListed') : t('journey.noCommonDay');
}

/** The map's hollow dot (#259), in words: the journey's days come from a timetable without dates. */
function estimatedHtml(station) {
    return hasEstimatedDays(station) ? noteHtml('triangle-alert', t('journey.estimatedOnly')) : '';
}

/**
 * The wait limit applies to each transfer, so the search can bridge a longer wait by riding away and back (F24).
 * Such a journey arrives no earlier than waiting would.
 */
function roundTripHtml(station) {
    if (!station.roundTripStation) return '';
    // The server names it as the timetables do: its ID, for the name shown, is in the path at the same place
    const id = station.path[station.pathNames.indexOf(station.roundTripStation)];
    return noteHtml('triangle-alert', t('journey.roundTrip', { station: stationName(id, station.roundTripStation) }));
}

function noteHtml(iconName, text, title = '') {
    return `<div class="journey-note"${title && ` title="${escapeHtml(title)}"`}>${icon(iconName)}`
        + `<span>${escapeHtml(text)}</span></div>`;
}

function journeyHtml(station) {
    return station.legs?.length ? tableHtml(legsHtml(station.legs, showsTrainDays(station))) : '';
}

function tableHtml(rowsHtml) {
    const timeLabel = shownWithTimes() ? t('journey.time') : '';
    return `<div class="journey-table"><div class="journey-thead"><span class="board-label">${escapeHtml(timeLabel)}`
        + `</span><span class="board-label">${escapeHtml(t('journey.station'))}</span></div>`
        + `${rowsHtml}</div>`;
}

function legsHtml(legs, withTrainDays) {
    let trainIndex = 0;
    return legs.map(leg => {
        if (leg.type === 'TRAIN') return trainLegHtml(leg, trainIndex++, withTrainDays);
        if (leg.type === 'TRANSFER') {
            return changeHtml(stationName(leg.fromStopId, leg.fromStation), durationText(leg.durationMinutes));
        }
        return '';
    }).join('');
}

/** Train number, times and direction, so the train can be found on the operator's site. */
function trainLegHtml(leg, trainIndex, withTrainDays) {
    const sub = [leg.headsign && t('journey.towards', { headsign: leg.headsign }), leg.operator].filter(Boolean).join(' · ');
    // The badge gets its own line under the station: beside it, a long train name squeezed the station name (#197)
    const from = `<span class="journey-from">${escapeHtml(stationName(leg.fromStopId, leg.fromStation))}</span>`
        + countryBadgeHtml(leg.fromCountry)
        + localNameHtml(leg.fromStopId, leg.fromStation)
        + `<div class="journey-badge-line">${trainBadgeHtml(leg, trainIndex)}`
        + `${estimatedBadgeHtml(leg)}${untimedBadgeHtml(leg.untimed)}</div>`
        + (sub ? `<div class="journey-sub">${escapeHtml(sub)}</div>` : '')
        + (withTrainDays ? trainDaysHtml(leg) : '');
    const duration = `<span class="journey-duration">${escapeHtml(durationText(leg.durationMinutes))}</span>`;
    return rowHtml(timeHtml(leg.departureTime), from, '')
        + rowHtml(timeHtml(leg.arrivalTime), arrivalHtml(leg.toStopId, leg.toStation), duration);
}

/** With the index journeyRoute gives the train's line, so that the badge matches its colour on the map. */
function trainBadgeHtml(leg, trainIndex) {
    return `<span class="train-badge level-${transferLevel(trainIndex)}">${escapeHtml(trainTitle(leg))}</span>`;
}

/** A train whose days are not published per date (#259), so the traveller checks them before going. */
function estimatedBadgeHtml(leg) {
    if (leg.daysEstimated !== true) return '';
    return `<span class="estimated-badge" title="${escapeHtml(t('journey.estimatedTitle'))}">`
        + `${escapeHtml(t('journey.estimated'))}</span>`;
}

/** When this train leaves, and whether it is the one that shares no day with the trains before it. */
function trainDaysHtml(leg) {
    if (!leg.runningDays) return '';
    const breaks = leg.breaksCommonDay === true;
    const text = [trainDaysText(leg.runningDays, leg.daysEstimated === true), breaks && t('journey.breaksCommonDay')]
        .filter(Boolean).join(' · ');
    return `<div class="journey-train-days${breaks ? ' is-breaking' : ''}">`
        + `${icon(breaks ? 'triangle-alert' : 'calendar')}<span>${escapeHtml(text)}</span></div>`;
}

function rowHtml(timeCellHtml, stationHtml, sideHtml) {
    return `<div class="journey-row"><div>${timeCellHtml}</div><div class="journey-station">${stationHtml}</div>`
        + `<div class="journey-side">${sideHtml}</div></div>`;
}

function arrivalHtml(stopId, name) {
    return `<span class="journey-to">→ ${escapeHtml(stationName(stopId, name))}</span>${localNameHtml(stopId, name)}`;
}

/** The station's own name under the one shown, when they differ (#205), so it can be matched with signs. */
function localNameHtml(stopId, name) {
    const local = localStationName(stopId, name);
    return local === null ? '' : `<div class="journey-local-name">${escapeHtml(local)}</div>`;
}

function changeHtml(name, duration) {
    const text = [t('journey.changeAt', { station: name }), duration].filter(Boolean).join(' · ');
    return `<div class="journey-change">${escapeHtml(text)}</div>`;
}

// The network reach's legs have no times (#281)
function timeHtml(gtfsTime) {
    if (gtfsTime == null) return '';
    return `<span class="journey-time">${fmtGtfsClock(gtfsTime)}</span>`;
}
