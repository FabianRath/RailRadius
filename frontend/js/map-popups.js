// The popups of both maps.
import { Popup } from '../vendor/v2/maplibre-gl/maplibre-gl.mjs';

export const POPUP_MAX_WIDTH = '360px';
const HOVER_LABEL_OFFSET_PX = 12;
const HOVER_LABEL_MAX_WIDTH = '240px';

/** A station's name above its dot, without a close button. */
export function addHoverLabel(targetMap, lngLat, text, maxWidth = HOVER_LABEL_MAX_WIDTH) {
    const label = new Popup({ closeButton: false, closeOnClick: false, offset: HOVER_LABEL_OFFSET_PX, maxWidth,
        className: 'station-popup station-hover' })
        .setLngLat(lngLat)
        .setText(text)
        .addTo(targetMap);
    snapToWholePixels(label.getElement());
    return label;
}

export function openPopup(targetMap, lngLat, html) {
    const popup = new Popup({ maxWidth: POPUP_MAX_WIDTH, className: 'station-popup' })
        .setLngLat(lngLat)
        .setHTML(html)
        .addTo(targetMap);
    snapToWholePixels(popup.getElement());
    return popup;
}

/**
 * MapLibre places a popup with translate(-50%, -100%), so a fractional or odd size puts it between pixels and its
 * text renders soft. Growing the content to an even whole-pixel size keeps every anchor on the pixel grid.
 */
function snapToWholePixels(popupElement) {
    const content = popupElement.querySelector('.maplibregl-popup-content');
    const outer = popupElement.getBoundingClientRect();
    const inner = content.getBoundingClientRect();
    content.style.width = `${inner.width + roundUpToEven(outer.width) - outer.width}px`;
    content.style.height = `${inner.height + roundUpToEven(outer.height) - outer.height}px`;
}

function roundUpToEven(px) {
    return Math.ceil(px / 2) * 2;
}
