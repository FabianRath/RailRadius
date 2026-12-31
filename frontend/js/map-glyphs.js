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

let worker = null;
let workerFailed = false;
// First character of a range -> the resolve and reject of the answers waited for
const waiting = new Map();
// Ranges drawn with the device's font only because their files did not load
let missed = new Set();

/** Answers MapLibre's requests for letters from now on; the worker asks for the Latin files at once. */
export function registerLetters(addProtocol) {
    if (worker) return;
    worker = new Worker(new URL('./glyph-worker.js', import.meta.url), { type: 'module' });
    worker.postMessage({ files: LATIN_FILES });
    worker.onmessage = ({ data: { first, letters, error } }) => {
        const answers = waiting.get(first) ?? [];
        waiting.delete(first);
        for (const { resolve, reject } of answers) {
            // A copy each, as MapLibre may hand its data on to its own worker
            if (letters) resolve({ data: letters.slice(0) });
            else reject(new Error(error));
        }
        if (error) missed.add(first);
    };
    // Its script did not load: nothing would ever answer
    worker.onerror = () => {
        workerFailed = true;
        for (const answers of waiting.values()) {
            answers.forEach(({ reject }) => reject(new Error('No worker for letters')));
        }
        waiting.clear();
    };
    addProtocol(PROTOCOL, ({ url }) => draw(Number.parseInt(url.slice(url.lastIndexOf('/') + 1), 10)));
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

function draw(first) {
    const files = FILES_BY_RANGE.get(first);
    if (!files || workerFailed) return Promise.reject(new Error(`No letters of our own from ${first}`));
    return new Promise((resolve, reject) => {
        if (!waiting.has(first)) {
            waiting.set(first, []);
            worker.postMessage({ first, files });
        }
        waiting.get(first).push({ resolve, reject });
    });
}
