// The station names on the map (#96, #108) and of the stations a numbered answer names (#481): from the files of names
// by area as far as a view, the list or a hovered dot needs them (name-files.js), unpacked in a worker. Without those
// files, while the server builds them, the map names whole regions from /api/station-labels as before (#244).
import {
    fetchBrowserData, fetchNameBytes, fetchNameFiles, fetchNameJson, fetchStationLabels
} from './api.js';
import { onStationLabelView, setStationLabels } from './map.js';
import { NameFiles } from './name-files.js';
import { regionAt, regionsInView, regionsOf } from './region-rules.js';
import { setNumberedName } from './station-names.js';
import { getLanguage } from './i18n.js';

// Region -> the labels of /api/station-labels, while the server has no files; null while they load
const listsByRegion = new Map();
let namesLoaded = Promise.resolve();
// The regions as /api/browser-data lists them; undefined until it has
let regions;
let worker = null;
let nextRequest = 1;
const waiting = new Map();
let mapShown = false;
let drawDue = false;

const files = new NameFiles({
    json: fetchNameJson,
    bytes: fetchNameBytes,
    unpack,
    // Asked for each file: main sets the page's language only after this module has run
    language: getLanguage,
    named: setNumberedName,
    changed: drawSoon,
});

/** From now on names the stations of each region the view shows, as far as its zoom names them. */
export function initStationLabels(stationNamesLoaded) {
    namesLoaded = stationNamesLoaded;
    mapShown = true;
    onStationLabelView(showNames);
}

/** The stream's parameters for a search from the place, and what numberedStations needs to read its answer. */
export function numberedSearch({ latitude, longitude }, timed) {
    const { params, told } = files.request(regionAt(regions ?? [], latitude, longitude)?.region);
    return { params, told, timed };
}

/** The stations of a stream's packed event, without their names. */
export function numberedStations(search, event) {
    return files.read(search, event);
}

/** Gives stations of numbered answers their names and countries; fails if a file they need doesn't come. */
export function nameStations(stations) {
    return files.name(stations);
}

async function showNames(bounds, zoom) {
    try {
        regions ??= regionsOf(await fetchBrowserData());
    } catch (error) {
        // No region list while the server builds its browser files, or without an engine: every region at once
        console.warn('The server lists no regions, so the map names the stations of all of them:', error);
        loadLabels(null);
        return;
    }
    try {
        if (files.version === null) {
            const version = await fetchNameFiles();
            // A numbered answer may have named one meanwhile
            if (version !== null && files.version === null) files.use(version);
        }
        const inView = regionsInView(regions, bounds).map(({ region }) => region);
        if (files.version === null) inView.forEach(loadLabels);
        else await Promise.all(inView.map(region => files.show(region, bounds, zoom)));
    } catch (error) {
        // Newer files may be there by now: the next move asks again
        files.version = null;
        console.warn('Station names are missing on the map:', error);
    }
}

async function loadLabels(region) {
    if (listsByRegion.has(region)) return;
    listsByRegion.set(region, null);
    try {
        listsByRegion.set(region, await fetchStationLabels(region));
        drawSoon();
    } catch (error) {
        // The next move asks again
        listsByRegion.delete(region);
        console.warn(`The map shows no station names of ${region ?? 'any region'}:`, error);
    }
}

// Once for all that comes in one task, as each time all names are laid out anew; once the interface language's names
// have settled
function drawSoon() {
    if (!mapShown || drawDue) return;
    drawDue = true;
    setTimeout(async () => {
        await namesLoaded;
        drawDue = false;
        const fromFiles = files.labels();
        setStationLabels(fromFiles.length > 0 ? fromFiles : [...listsByRegion.values()].flatMap(list => list ?? []));
    });
}

function unpack(request) {
    worker ??= startWorker();
    const id = nextRequest++;
    return new Promise((resolve, reject) => {
        waiting.set(id, { resolve, reject });
        worker.postMessage({ ...request, id });
    });
}

function startWorker() {
    const started = new Worker(new URL('./station-table-worker.js', import.meta.url), { type: 'module' });
    started.onmessage = ({ data }) => {
        const { resolve, reject } = waiting.get(data.id);
        waiting.delete(data.id);
        if (data.failed) reject(new Error(data.failed)); else resolve(data.result);
    };
    // It failed to load or crashed: whoever waits falls back, and the next request starts another
    started.onerror = event => {
        worker = null;
        started.terminate();
        waiting.forEach(({ reject }) => reject(new Error(event.message || 'The names worker stopped')));
        waiting.clear();
    };
    return started;
}
