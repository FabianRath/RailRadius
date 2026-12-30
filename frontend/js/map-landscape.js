// The admin panel's landscape map (#349), loaded with the panel only.
import { Map, NavigationControl, addProtocol } from '../vendor/v2/maplibre-gl/maplibre-gl.mjs';
import { addHoverLabel, POPUP_MAX_WIDTH } from './map-popups.js';
import { exaggerationAt, HEIGHT_SOURCE, LANDSCAPE_PROTOCOL } from './landscape-style.js';

const LANDSCAPE_MAX_ZOOM = 11;
const LANDSCAPE_MAX_PITCH_DEG = 80;
const LANDSCAPE_VIEW = { pitch: 55, bearing: -12 };

/**
 * A second map with the admin landscape (#349) in `container`, in a style of landscapeStyle, first showing `home`
 * ([[west, south], [east, north]]). loadTile(url) resolves to a height tile's elevation as an ImageBitmap,
 * heightFactor() is how high the visitor asks the mountains to be, read again by updateHeight(), and
 * labelAt(place, kmPerPx) gives the label ({ longitude, latitude, text }) of the station at the mouse, or null.
 */
export function createLandscapeMap(container, { style, home, loadTile, heightFactor, labelAt }) {
    addProtocol(LANDSCAPE_PROTOCOL, async ({ url }) => ({ data: await loadTile(url) }));
    const landscape = new Map({ container, style, bounds: home, fitBoundsOptions: LANDSCAPE_VIEW,
        maxZoom: LANDSCAPE_MAX_ZOOM, maxPitch: LANDSCAPE_MAX_PITCH_DEG, attributionControl: { compact: false } });
    landscape.addControl(new NavigationControl({ visualizePitch: true }), 'top-right');
    let exaggeration = null;
    function applyHeight() {
        const next = exaggerationAt(heightFactor(), landscape.getZoom());
        if (next === exaggeration) return;
        exaggeration = next;
        landscape.setTerrain(next > 0 ? { source: HEIGHT_SOURCE, exaggeration: next } : null);
    }
    landscape.once('style.load', () => {
        applyHeight();
        landscape.on('zoomend', applyHeight);
    });
    bindLandscapeHover(landscape, labelAt);
    return {
        // PROTOTYPE
        map: landscape,
        updateHeight() {
            if (exaggeration !== null) applyHeight();
        },
        showHome() {
            landscape.fitBounds(home, LANDSCAPE_VIEW);
        },
        remove() {
            landscape.remove();
        },
    };
}

function bindLandscapeHover(landscape, labelAt) {
    let shownLabel = null;
    let popup = null;
    function show(label) {
        if (label?.text === shownLabel?.text) return;
        popup?.remove();
        popup = label && addHoverLabel(landscape, [label.longitude, label.latitude], label.text, POPUP_MAX_WIDTH);
        shownLabel = label;
    }
    landscape.on('mousemove', ({ lngLat, point }) => {
        // The ground a pixel further, as a map unit is longer on screen near the viewer than at the horizon
        const beside = landscape.unproject([point.x + 1, point.y]);
        show(labelAt({ longitude: lngLat.lng, latitude: lngLat.lat }, lngLat.distanceTo(beside) / 1000));
    });
    landscape.on('mouseout', () => show(null));
}
