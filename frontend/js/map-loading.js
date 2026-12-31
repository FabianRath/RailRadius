// What comes before the page's map (#420): MapLibre itself, two thirds of the page's bytes, asked for only after the
// form works, and the calls to the map made meanwhile, so a search and its list don't wait for it.

import { registerLetters, startLetters } from './map-glyphs.js';

// MapLibre's classes, for the other map modules once loadMapLibrary() has answered
export let Map, Marker, Popup, LngLatBounds, NavigationControl, addProtocol;

export async function loadMapLibrary() {
    startLetters();
    ({ Map, Marker, Popup, LngLatBounds, NavigationControl, addProtocol }
        = await import('../vendor/v2/maplibre-gl/maplibre-gl.mjs'));
    registerLetters(addProtocol);
}

let waiting = [];
let run = call => waiting.push(call);

/** Makes the call on the page's map now, or once the map is there; never if there will be none. */
export function onMap(call) {
    run(call);
}

/** The map is there: makes the calls that waited, in their order. */
export function mapIsReady() {
    run = call => call();
    waiting.forEach(run);
    waiting = [];
}

/** There will be no map: forgets the calls that waited, and all that follow. */
export function mapWillNotCome() {
    run = () => {};
    waiting = [];
}
