// The selected station's journey, in its own column beside the map so it never covers the route drawn on it (F22).
import {
    countryBadgeHtml, escapeHtml, fmtChanges, fmtGtfsClock, fmtMins
} from './util.js';
import { icon } from './icons.js';
import { clearJourney, hasCoordinates, MAX_TRANSFER_LEVEL, showJourney } from './map.js';
import { journeyRoute } from './journey.js';
import { getStation } from './reachability.js';
import {
    runningDaysText, showsTrainDays, trainDaysText
} from './running-days.js';
import { t } from './i18n.js';
import { localStationName, stationName } from './station-names.js';
import { dismissClickHint } from './click-hint.js';

const panel = document.getElementById('stationDetails');
const body = document.getElementById('stationDetailsBody');
const closeButton = document.getElementById('stationDetailsClose');

export function initStationDetails() {
    closeButton.addEventListener('click', closeStationDetails);
    document.addEventListener('keydown', e => {
        if (e.key === 'Escape') closeStationDetails();
    });
}

/** Lists the journey in the journey column and draws it on the map, hiding all stations not on it. */
export function showStationDetails(station) {
    body.innerHTML = stationDetailsHtml(station);
    body.scrollTop = 0;
    panel.hidden = false;
    closeButton.focus();
    dismissClickHint();
    showJourney(journeyRoute(station, stopCoordinates));
}

/** Every stop on the way is a reachable station itself, so its coordinates come from the results. */
function stopCoordinates(stopId) {
    const station = getStation(stopId);
    return station && hasCoordinates(station.latitude, station.longitude)
        ? [station.longitude, station.latitude] : null;
}

export function closeStationDetails() {
    if (panel.hidden) return;
    panel.hidden = true;
    clearJourney();
}

function stationDetailsHtml(station) {
    return summaryHtml(station)
        + runningDaysHtml(station)
        + roundTripHtml(station)
        + journeyHtml(station);
}

function summaryHtml(station) {
    const trainLegs = (station.legs ?? []).filter(leg => leg.type === 'TRAIN');
    const times = trainLegs.length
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

function changesText(transfers) {
    if (transfers == null) return '';
    if (transfers === 0) return t('journey.direct');
    return fmtChanges(transfers);
}

function durationText(minutes) {
    return minutes == null ? '' : fmtMins(minutes);
}

/**
 * The search compares the trains' days by weekday and 6-week period only, so a journey can pass whose trains never all
 * run on one date (B33).
 */
function runningDaysHtml(station) {
    if (station.hasCommonDay === false) {
        return noteHtml('triangle-alert', escapeHtml(noCommonDayText(station.legs)));
    }
    if (!station.runningDays) return '';
    return noteHtml('calendar', escapeHtml(runningDaysText(station.runningDays)));
}

/**
 * Points to each train's days, where the train after which no common day is left is marked; a journey without legs
 * has only its path.
 */
function noCommonDayText(legs) {
    return legs?.some(leg => leg.runningDays) ? t('journey.noCommonDayListed') : t('journey.noCommonDay');
}

/**
 * The wait limit applies to each transfer, so the search can bridge a longer wait by riding away and back (F24).
 * Such a journey arrives no earlier than waiting would.
 */
function roundTripHtml(station) {
    if (!station.roundTripStation) return '';
    return noteHtml('triangle-alert', escapeHtml(t('journey.roundTrip', { station: station.roundTripStation })));
}

function noteHtml(iconName, textHtml) {
    return `<div class="journey-note">${icon(iconName)}<span>${textHtml}</span></div>`;
}

function journeyHtml(station) {
    if (station.legs?.length) return tableHtml(legsHtml(station.legs, showsTrainDays(station)));
    if (station.path?.length > 1) return tableHtml(pathHtml(station));
    return '';
}

function tableHtml(rowsHtml) {
    return `<div class="journey-thead"><span class="board-label">${escapeHtml(t('journey.time'))}</span>`
        + `<span class="board-label">${escapeHtml(t('journey.station'))}</span></div>`
        + rowsHtml;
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
    // Same index journeyRoute gives the train's line, so the badge matches its colour on the map
    const level = Math.min(trainIndex, MAX_TRANSFER_LEVEL);
    // The badge gets its own line under the station: beside it, a long train name squeezed the station name (#197)
    const from = `<span class="journey-from">${escapeHtml(stationName(leg.fromStopId, leg.fromStation))}</span>`
        + countryBadgeHtml(leg.fromCountry)
        + localNameHtml(leg.fromStopId, leg.fromStation)
        + `<div class="journey-badge-line"><span class="train-badge level-${level}">${escapeHtml(trainTitle(leg))}</span></div>`
        + (sub ? `<div class="journey-sub">${escapeHtml(sub)}</div>` : '')
        + (withTrainDays ? trainDaysHtml(leg) : '');
    const duration = `<span class="journey-duration">${escapeHtml(durationText(leg.durationMinutes))}</span>`;
    return rowHtml(timeHtml(leg.departureTime), from, '')
        + rowHtml(timeHtml(leg.arrivalTime), arrivalHtml(leg.toStopId, leg.toStation), duration);
}

/** When this train leaves, and whether it is the one that shares no day with the trains before it. */
function trainDaysHtml(leg) {
    if (!leg.runningDays) return '';
    const breaks = leg.breaksCommonDay === true;
    const text = [trainDaysText(leg.runningDays), breaks && t('journey.breaksCommonDay')]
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

function timeHtml(gtfsTime) {
    return `<span class="journey-time">${fmtGtfsClock(gtfsTime)}</span>`;
}

/**
 * Feeds split a train's name differently between route name and train number: "Ex 42" + "42", "ICE" + "2",
 * "A10-1" + "RJ 658", "33" + "ICE 2310". Shows what is written on the train; line numbers like "A10-1" or "33"
 * mean nothing to passengers, so a route name that is no category is dropped.
 */
function trainTitle(leg) {
    const name = leg.trainName;
    const number = leg.trainNumber;
    if (!number) return name || t('journey.train');
    const numeric = /^\d+$/.test(number);
    if (name?.split(/\s+/).includes(number)) return name;
    if (numeric && name && /^\p{L}+$/u.test(name)) return `${name} ${number}`;
    return numeric ? t('journey.trainNumber', { number }) : number;
}

/** Fallback when the backend sent no legs: only the station sequence is known. */
function pathHtml(station) {
    const ids = station.path;
    const names = ids.map((id, i) => station.pathNames?.[i] || id);
    const noTime = '<span class="journey-time">—</span>';
    return rowHtml(noTime, `<span class="journey-from">${escapeHtml(stationName(ids[0], names[0]))}</span>`, '')
        + ids.slice(1, -1).map((id, i) => changeHtml(stationName(id, names[i + 1]))).join('')
        + rowHtml(noTime, arrivalHtml(ids.at(-1), names.at(-1)), '');
}
