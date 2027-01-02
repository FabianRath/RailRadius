// The landscape page's relief (#465), off the page's thread: loads a heights file and answers requests for height tiles
// from it and for relief tiles, painted in the colours last sent. A finer file gets a worker of its own, so tiles of
// the shown one are answered meanwhile.
import { fetchLandscapeHeights } from './api.js';
import { TILE_SIZE, elevationTile, heightScale, reliefTile } from './landscape-field.js';
import { decodeHeights } from './landscape-page-rules.js';

let field = null;
// The field's heights run up to its busiest station's
let heightOf = null;
// The theme's, which may change while a file loads
let colours = null;

self.onmessage = ({ data }) => {
    colours = data.colours ?? colours;
    if (data.path) load(data.path).catch(error => self.postMessage({ error: error.message }));
    else if (data.tile !== undefined) sendTile(data);
};

async function load(path) {
    field = decodeHeights(await fetchLandscapeHeights(path));
    heightOf = heightScale([{ trainsPerDay: field.busiest }]);
    self.postMessage({ loaded: true });
}

async function sendTile({ tile, z, x, y, relief }) {
    const pixels = relief ? reliefTile(field, colours, heightOf, z, x, y) : elevationTile(field, z, x, y);
    const image = await createImageBitmap(new ImageData(pixels, TILE_SIZE, TILE_SIZE));
    self.postMessage({ tile, image }, [image]);
}
