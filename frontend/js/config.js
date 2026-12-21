// The backend serves this frontend, so API calls stay on the same origin.
export const API_BASE = '';

// OpenFreeMap: free (also commercially), no API key, no request limits.
export const MAP_STYLE_URL = 'https://tiles.openfreemap.org/styles/dark';
// The same host's bare tiles and fonts, for the admin landscape's own style
export const MAP_TILES_URL = 'https://tiles.openfreemap.org/planet';
export const MAP_GLYPHS_URL = 'https://tiles.openfreemap.org/fonts/{fontstack}/{range}.pbf';
export const MAP_CENTER = [10.4515, 51.1657]; // [lon, lat], centre of Germany
export const MAP_ZOOM = 5;
