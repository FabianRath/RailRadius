// The lines of a shown journey on the page's map; its stops are drawn by map-stations.
import { cssVar } from './util.js';
import { EMPTY_COLLECTION, setPaint } from './map-base.js';

const LINE_WIDTH_PX = 5;
const CASING_WIDTH_PX = 9;
const UNMATCHED_WIDTH_PX = 3;
// Dash and gap, in line widths
const UNMATCHED_DASH = [2, 2];
// A train with estimated days (#259) and a line without timetable (#297) are dashed lines
const ESTIMATED_DASH = [1.5, 1];

export function addJourneyLineLayers(map) {
    map.addSource('journey', { type: 'geojson', data: EMPTY_COLLECTION });
    // A stop pair the tracks don't join (#110) is dashed and has no casing, so it doesn't pass for track
    const onTrack = ['!', ['get', 'unmatched']];
    map.addLayer({ id: 'journey-casing', type: 'line', source: 'journey', filter: onTrack,
        layout: { 'line-join': 'round', 'line-cap': 'round' },
        paint: { 'line-width': CASING_WIDTH_PX } });
    map.addLayer({ id: 'journey-lines', type: 'line', source: 'journey',
        filter: ['all', onTrack, ['!', ['get', 'dashed']]],
        layout: { 'line-join': 'round', 'line-cap': 'round' },
        paint: { 'line-width': LINE_WIDTH_PX } });
    map.addLayer({ id: 'journey-dashed', type: 'line', source: 'journey',
        filter: ['all', onTrack, ['get', 'dashed']],
        layout: { 'line-join': 'round' },
        paint: { 'line-width': LINE_WIDTH_PX, 'line-dasharray': ESTIMATED_DASH } });
    map.addLayer({ id: 'journey-unmatched', type: 'line', source: 'journey', filter: ['get', 'unmatched'],
        layout: { 'line-join': 'round' },
        paint: { 'line-width': UNMATCHED_WIDTH_PX, 'line-dasharray': UNMATCHED_DASH } });
}

/** colorByLevel is the paint expression for a line's level, as the dots have it. */
export function applyJourneyLineColors(map, colorByLevel) {
    setPaint(map, ['journey-casing'], 'line-color', cssVar('--marker-stroke'));
    setPaint(map, ['journey-lines', 'journey-dashed', 'journey-unmatched'], 'line-color', colorByLevel);
}

/**
 * Draws the lines ([lon, lat] coordinates, a level for the colour, unmatched for a stop pair off the tracks, dashed
 * for a train whose days are estimated or a line without timetable); none removes those drawn before.
 */
export function setJourneyLines(map, lines) {
    const features = lines.map(line => ({ type: 'Feature',
        geometry: { type: 'LineString', coordinates: line.coordinates },
        properties: { level: line.level, unmatched: line.unmatched, dashed: line.dashed } }));
    map.getSource('journey').setData({ type: 'FeatureCollection', features });
}
