// Loads the files of outlines and draws ranges of letters from them, off the page's thread: a first view asks for some
// 700 letters, which would hold the page up (map-glyphs.js).
import { drawGlyph, glyphFile, unpackGlyphs } from './glyph-outlines.js';

const FOLDER = '../vendor/v2/glyphs-1/';
// The map waits for its letters with what it draws around them, so a file that does not come is given up
const FETCH_TIMEOUT_MS = 10_000;
const RANGE_LENGTH = 256;

const loads = new Map();
const failed = new Set();

self.onmessage = async ({ data: { first, files } }) => {
    const loaded = Promise.all(files.map(load));
    // The first message only asks for files ahead of the map
    if (first === undefined) {
        loaded.catch(() => {});
        return;
    }
    try {
        const outlines = new Map((await loaded).flatMap(letters => [...letters]));
        const letters = glyphFile(Array.from({ length: RANGE_LENGTH }, (_, i) => first + i)
            .filter(code => outlines.has(code))
            .map(code => ({ code, ...drawGlyph(outlines.get(code)) })));
        self.postMessage({ first, letters }, [letters]);
    } catch (error) {
        self.postMessage({ first, error: error.message });
    }
};

/** A file's outlines, asked for once; after a failure the next range asks again. */
function load(file) {
    if (!loads.has(file)) {
        const loading = fetchOutlines(file);
        loads.set(file, loading);
        loading.catch(() => {
            loads.delete(file);
            failed.add(file);
        });
    }
    return loads.get(file);
}

async function fetchOutlines(file) {
    // Past the browser's cache after a failure, which may hold the damaged file for the folder's whole year
    const response = await fetch(new URL(FOLDER + file, import.meta.url),
        { cache: failed.has(file) ? 'reload' : 'default', signal: AbortSignal.timeout(FETCH_TIMEOUT_MS) });
    if (!response.ok) throw new Error(`HTTP ${response.status} for ${file}`);
    return unpackGlyphs(new Uint8Array(await response.arrayBuffer()));
}
