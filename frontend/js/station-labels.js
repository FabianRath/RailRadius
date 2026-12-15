// The station names on the map (#96, #108): each region's from the server once the view shows it, so a visitor
// downloads only the names of the regions they look at (#244). The same with or without the browser engine, which
// holds one region's stations and loads after the first view.
import { fetchBrowserData, fetchStationLabels } from './api.js';
import { onStationLabelView, setStationLabels } from './map.js';
import { regionsInView, regionsOf } from './region-rules.js';
import { stationName } from './station-names.js';

// Region -> its labels with the names in the interface language; empty while they load
const labelsByRegion = new Map();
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
        return;
    }
    onStationLabelView(bounds => regionsInView(regions, bounds).forEach(({ region }) => loadLabels(region)));
}

async function loadLabels(region) {
    if (labelsByRegion.has(region)) return;
    labelsByRegion.set(region, []);
    try {
        const labels = await fetchStationLabels(region);
        await namesLoaded;
        labelsByRegion.set(region, labels.map(label => ({ ...label, name: stationName(label.id, label.name) })));
        setStationLabels([...labelsByRegion.values()].flat());
    } catch (error) {
        // The next move asks again
        labelsByRegion.delete(region);
        console.warn(`The map shows no station names of ${region ?? 'any region'}:`, error);
    }
}
