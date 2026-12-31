// The maps' label letters (#480): MapLibre asks for them in ranges of 256 characters, and glyph-worker.js draws those
// from our own files of outlines, off the page's thread. A range it rejects MapLibre draws with a font of the device,
// which is what becomes of every other range and of one whose files don't load.
import { MAP_GLYPHS_URL } from './config.js';

const PROTOCOL = MAP_GLYPHS_URL.split(':')[0];
const LATIN_FILES = ['core.bin', 'more.bin'];
// By a range's first character: the files that hold all letters the font has of it (scripts/glyphs/build.mjs)
const FILES_BY_RANGE = new Map([
    ...[0, 256, 512, 7680, 8192].map(first => [first, LATIN_FILES]),
    [1024, ['cyrillic.bin']],
]);
// What a first view of Europe asks for: Latin, and the Romanian Ș and Ț in the third
const FIRST_VIEW_RANGES = [0, 256, 512];

let worker = null;
let workerFailed = false;
// By a range's first character: { letters: a promise of MapLibre's file, resolve, reject }
const answers = new Map();
// Ranges left to the device's font only because their files did not load
let missed = new Set();

/**
 * Starts the worker and has it draw what the map will ask for first: a slow phone needs half a second for that, which
 * then passes while the library and the style arrive.
 */
export function startLetters() {
    if (worker) return;
    worker = new Worker(new URL('./glyph-worker.js', import.meta.url), { type: 'module' });
    worker.onmessage = ({ data: { first, letters, error } }) => {
        const answer = answers.get(first);
        if (letters) {
            answer.resolve(letters);
            return;
        }
        answers.delete(first);
        missed.add(first);
        answer.reject(new Error(error));
    };
    // Its script did not load: nothing would ever answer
    worker.onerror = () => {
        workerFailed = true;
        answers.forEach(({ reject }) => reject(new Error('No worker for letters')));
    };
    // The map is told when it asks
    FIRST_VIEW_RANGES.forEach(first => draw(first).catch(() => {}));
}

/** Answers MapLibre's requests for letters from now on. */
export function registerLetters(addProtocol) {
    addProtocol(PROTOCOL, async ({ url }) => {
        const letters = await draw(Number.parseInt(url.slice(url.lastIndexOf('/') + 1), 10));
        // A copy, as MapLibre may hand its data on to its own worker
        return { data: letters.slice(0) };
    });
}

/**
 * MapLibre keeps a range it could not get, and the letters it drew instead, for as long as the map lives. So once files
 * that did not load are there after all, asked for again when the map is moved, the map forgets them.
 */
export function retryLettersOnMove(map) {
    map.on('moveend', async () => {
        if (missed.size === 0) return;
        const again = [...missed];
        missed = new Set();
        try {
            await Promise.all(again.map(draw));
        } catch {
            // Noted as missed again, for the next move
            return;
        }
        map.setGlyphs(MAP_GLYPHS_URL);
    });
}

/** A range's letters as MapLibre's file, drawn once. */
function draw(first) {
    const files = FILES_BY_RANGE.get(first);
    if (!files || workerFailed) return Promise.reject(new Error(`No letters of our own from ${first}`));
    if (!answers.has(first)) {
        const answer = {};
        answer.letters = new Promise((resolve, reject) => Object.assign(answer, { resolve, reject }));
        answers.set(first, answer);
        worker.postMessage({ first, files });
    }
    return answers.get(first).letters;
}
