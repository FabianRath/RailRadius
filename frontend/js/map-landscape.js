// The landscape's MapLibre map, of the landscape page (#465) and, until #469, the admin panel's Network tab (#349).
// The library is loaded first, by map-loading's loadMapLibrary (on the admin panel's page its search map has).
import { addProtocol, Map, NavigationControl } from './map-loading.js';
import { addHoverLabel, POPUP_MAX_WIDTH } from './map-popups.js';
import { LEVELS } from './landscape-field.js';
import { exaggerationAt, HEIGHT_SOURCE, LANDSCAPE_PROTOCOL, reliefSource } from './landscape-style.js';
import { cssVar, hexToRgb } from './util.js';

const LANDSCAPE_MAX_ZOOM = 11;
const LANDSCAPE_MAX_PITCH_DEG = 80;
const LANDSCAPE_VIEW = { pitch: 55, bearing: -12 };
// Where a station found is looked at from: near enough that its neighbours' peaks are named
const STATION_ZOOM = 8.5;

/** The style's colours, from tokens.css: they differ by theme. */
export function landscapeColours() {
    const colour = name => cssVar(`--landscape-${name}`);
    return {
        land: colour(0), water: colour('water'), rail: colour('rail'), border: colour('border'),
        label: colour('label'), labelHalo: colour('label-halo'), sky: colour('sky'), horizon: colour('horizon'),
    };
}

/** The relief's colours as [r, g, b], one per level, for its painting. */
export function reliefColours() {
    return LEVELS.map((level, index) => hexToRgb(cssVar(`--landscape-${index}`)));
}

/**
 * A map with the landscape in `container`, in a style of landscapeStyle, first showing `home`
 * ([[west, south], [east, north]]); throws without WebGL. loadTile(url) resolves to a height tile's elevation as an
 * ImageBitmap, heightFactor() is how high the visitor asks the mountains to be, read again by updateHeight(), and
 * labelAt(place, kmPerPx, pointer) gives the station at a pointer ('mouse' or 'touch') as { longitude, latitude,
 * text, station }, or null. A click or tap pins the label there and calls onPick(station).
 */
export function createLandscapeMap(container, {
    style, home, loadTile, heightFactor, labelAt, onPick = () => {}, attribution, locale,
}) {
    addProtocol(LANDSCAPE_PROTOCOL, async ({ url }) => ({ data: await loadTile(url) }));
    const landscape = new Map({ container, style, bounds: home, fitBoundsOptions: LANDSCAPE_VIEW,
        maxZoom: LANDSCAPE_MAX_ZOOM, maxPitch: LANDSCAPE_MAX_PITCH_DEG,
        attributionControl: { compact: false, customAttribution: attribution }, locale });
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
    const label = bindLandscapeLabel(landscape, labelAt, onPick);
    let relief = 'relief';
    return {
        updateHeight() {
            if (exaggeration !== null) applyHeight();
        },
        showHome() {
            label.pin(null);
            landscape.fitBounds(home, LANDSCAPE_VIEW);
        },
        /** Flies to a station's label and keeps it; jumps for a visitor who turned animations off. */
        flyTo(target) {
            label.pin(target);
            landscape.flyTo({ center: [target.longitude, target.latitude], zoom: STATION_ZOOM, ...LANDSCAPE_VIEW });
        },
        /** Calls back once the relief stands on its heights, without waiting for the base map's tiles. */
        whenShown(callback) {
            const check = () => {
                if (!landscape.getSource(HEIGHT_SOURCE) || !landscape.isSourceLoaded(relief)
                    || (landscape.getTerrain() && !landscape.isSourceLoaded(HEIGHT_SOURCE))) return;
                landscape.off('render', check);
                callback();
            };
            landscape.on('render', check);
        },
        setData(source, data) {
            whenStyled(landscape, () => landscape.getSource(source).setData(data));
        },
        /**
         * Puts a finer relief and finer heights (loadTile answers with them from now on) in place of the shown ones,
         * without moving the view: the old ones stay until the new are drawn.
         */
        refine(canvas, bounds) {
            whenStyled(landscape, () => {
                const coarse = relief;
                relief = 'relief-full';
                landscape.addSource(relief, reliefSource(canvas, bounds));
                landscape.addLayer({ id: relief, type: 'raster', source: relief,
                    paint: { 'raster-fade-duration': 0 } }, 'water');
                // Reloads the height tiles in view while the old ones stay
                landscape.refreshTiles(HEIGHT_SOURCE);
                landscape.once('idle', () => {
                    landscape.removeLayer(coarse);
                    landscape.removeSource(coarse);
                });
            });
        },
        /** After the theme changed and the relief's canvas was painted again. */
        recolour(colours) {
            whenStyled(landscape, () => {
                // The source reads its canvas once, unless it plays
                landscape.getSource(relief).play();
                landscape.getSource(relief).pause();
                applyColours(landscape, colours);
            });
        },
        remove() {
            landscape.remove();
        },
    };
}

/** Sources and layers can be changed once the style is there; isStyleLoaded() is also false while tiles load. */
function whenStyled(landscape, change) {
    if (landscape.getSource(HEIGHT_SOURCE)) change();
    else landscape.once('style.load', change);
}

function applyColours(landscape, colours) {
    landscape.setPaintProperty('land', 'background-color', colours.land);
    landscape.setPaintProperty('water', 'fill-color', colours.water);
    landscape.setPaintProperty('tracks', 'line-color', colours.rail);
    landscape.setPaintProperty('borders', 'line-color', colours.border);
    landscape.setPaintProperty('names', 'text-color', colours.label);
    landscape.setPaintProperty('names', 'text-halo-color', colours.labelHalo);
    landscape.setSky({ ...landscape.getSky(), 'sky-color': colours.sky, 'horizon-color': colours.horizon,
        'fog-color': colours.horizon });
}

/** One label: the station under the mouse, else the one clicked, tapped or flown to. */
function bindLandscapeLabel(landscape, labelAt, onPick) {
    let pinned = null;
    let shown = null;
    let popup = null;
    function show(label) {
        if (label?.text === shown?.text) return;
        popup?.remove();
        popup = label && addHoverLabel(landscape, [label.longitude, label.latitude], label.text, POPUP_MAX_WIDTH);
        shown = label;
    }
    function pin(label) {
        pinned = label;
        show(label);
    }
    function labelUnder({ lngLat, point }, pointer) {
        // The ground a pixel further, as a map unit is longer on screen near the viewer than at the horizon
        const beside = landscape.unproject([point.x + 1, point.y]);
        return labelAt({ longitude: lngLat.lng, latitude: lngLat.lat }, lngLat.distanceTo(beside) / 1000, pointer);
    }
    landscape.on('mousemove', event => show(labelUnder(event, 'mouse') ?? pinned));
    landscape.on('mouseout', () => show(pinned));
    landscape.on('click', event => {
        const label = labelUnder(event, event.originalEvent.pointerType === 'touch' ? 'touch' : 'mouse');
        pin(label);
        if (label) onPick(label.station);
    });
    return { pin };
}
