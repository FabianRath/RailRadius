// The station names on the map (#96, #108): each region's from the server once the view shows it, so a visitor
// downloads only the names of the regions they look at (#244). The same with or without the browser engine, which
// holds one region's stations and loads after the first view. The server's stream leaves out what they say.
import { fetchBrowserData, fetchStationLabels } from './api.js';
import { onStationLabelView, setStationLabels } from './map.js';
import { regionsInView, regionsOf } from './region-rules.js';

// Region -> its labels as the server sent them: { version, stations: by ID }; null while they load
const listsByRegion = new Map();
let namesLoaded = Promise.resolve();

/** From now on names the stations of each region the view shows, once stationNamesLoaded has settled. */
export async function initStationLabels(stationNamesLoaded) {
    namesLoaded = stationNamesLoaded;
    let regions;
    try {
        regions = regionsOf(await fetchBrowserData());
    } catch (error) {
        // No region list while the server builds its browser files, or without an engine: every region at once
        console.warn('The server lists no regions, so the map names the stations of all of them:', error);
        loadLabels(null);
        // Loads them once: a move asks again only after a failure
        onStationLabelView(() => loadLabels(null));
        return;
    }
    onStationLabelView(bounds => regionsInView(regions, bounds).forEach(({ region }) => loadLabels(region)));
}

/** The loaded labels that have the station: { version, stations: its region's by ID }; undefined without any. */
export function labelsWith(stationId) {
    return [...listsByRegion.values()].find(list => list?.stations.has(stationId));
}

async function loadLabels(region) {
    if (listsByRegion.has(region)) return;
    listsByRegion.set(region, null);
    try {
        const { version, labels } = await fetchStationLabels(region);
        listsByRegion.set(region, { version, stations: new Map(labels.map(label => [label.id, label])) });
        await namesLoaded;
        setStationLabels([...listsByRegion.values()].flatMap(list => list ? [...list.stations.values()] : []));
    } catch (error) {
        // The next move asks again
        listsByRegion.delete(region);
        console.warn(`The map shows no station names of ${region ?? 'any region'}:`, error);
    }
}
