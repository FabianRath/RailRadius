// The backend serves this frontend, so API calls stay on the same origin.
export const API_BASE = '';

// The maps' label letters come from no host: map-glyphs.js answers this address with letters the page draws itself
export const MAP_GLYPHS_URL = 'letters://{fontstack}/{range}';
export const MAP_CENTER = [10.4515, 51.1657]; // [lon, lat], centre of Germany
export const MAP_ZOOM = 5;
