// The landscape page's relief (#465), off the page's thread: loads a heights file, paints it, again after a change of
// theme, and answers requests for height tiles from it. A finer file gets a worker of its own, so tiles of the shown
// one are answered meanwhile.
import { fetchLandscapeHeights } from './api.js';
import { TILE_SIZE, elevationTile, heightScale, reliefPixels } from './landscape-field.js';
import { decodeHeights } from './landscape-page-rules.js';

// Painted in bands, so the only picture of all 15 million cells is the canvas's own
const BAND_ROWS = 256;

let field = null;
// The theme's, which may change while a file loads
let colours = null;

self.onmessage = ({ data }) => {
    colours = data.colours ?? colours;
    if (data.path) load(data.path).catch(error => self.postMessage({ error: error.message }));
    else if (data.colours) paint();
    else sendTile(data);
};

async function load(path) {
    field = decodeHeights(await fetchLandscapeHeights(path));
    paint();
}

/** Posts the field's picture with where it lies. Nothing while the first file is still loading. */
function paint() {
    if (!field) return;
    const { heights, ...grid } = field;
    const { width, height, busiest } = grid;
    const heightOf = heightScale([{ trainsPerDay: busiest }]);
    const canvas = new OffscreenCanvas(width, height);
    const context = canvas.getContext('2d');
    for (let row = 0; row < height; row += BAND_ROWS) {
        const rows = Math.min(BAND_ROWS, height - row);
        context.putImageData(new ImageData(reliefPixels(field, colours, heightOf, row, rows), width, rows), 0, row);
    }
    const relief = canvas.transferToImageBitmap();
    self.postMessage({ grid, relief }, [relief]);
}

async function sendTile({ tile, z, x, y }) {
    const heights = await createImageBitmap(new ImageData(elevationTile(field, z, x, y), TILE_SIZE, TILE_SIZE));
    self.postMessage({ tile, heights }, [heights]);
}
