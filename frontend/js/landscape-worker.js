// Builds the admin landscape's terrain (#349) off the page's thread: takes the server's answer as bytes, so the page
// doesn't even parse it, posts its progress and, once, what the map draws. Then it answers requests for height tiles.
import {
    TILE_SIZE, boundsOf, elevationTile, heightField, heightScale, reliefPixels, thinned, withAloneKm,
} from './landscape-field.js';

const PROGRESS_INTERVAL_MS = 200;

let field = null;

self.onmessage = ({ data }) => {
    if (data.answer) build(data).catch(error => self.postMessage({ error: error.message }));
    else sendTile(data);
};

/** colours: [r, g, b] per level. */
async function build({ answer, colours }) {
    const { stations, stretches } = JSON.parse(new TextDecoder().decode(answer));
    if (stations.length === 0) {
        self.postMessage({ stations, stretches });
        return;
    }
    let posted = performance.now();
    field = heightField(stations, stretches, progress => {
        if (performance.now() - posted < PROGRESS_INTERVAL_MS) return;
        self.postMessage({ progress });
        posted = performance.now();
    });
    const relief = await createImageBitmap(
        new ImageData(reliefPixels(field, colours, heightScale(stations)), field.width, field.height));
    // No more detail than the relief under them: all their points would freeze the page for a second on full data
    const tracks = stretches.map(stretch => ({ ...stretch, points: thinned(stretch.points, field.cellKm) }));
    self.postMessage({ stations: withAloneKm(stations), stretches: tracks, bounds: boundsOf(field), relief }, [relief]);
}

async function sendTile({ tile, z, x, y }) {
    const heights = await createImageBitmap(new ImageData(elevationTile(field, z, x, y), TILE_SIZE, TILE_SIZE));
    self.postMessage({ tile, heights }, [heights]);
}
