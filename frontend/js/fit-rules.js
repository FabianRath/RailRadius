// The margin around what the map moves to, DOM-free (map.js applies it).
const FIT_PADDING_PX = 50;
// Where a panel leaves only a strip of the map, as on phones, a fixed margin would use up the strip
const MAX_PADDING_SHARE = 0.15;

/**
 * The padding ({ top, left, right, bottom }, in px) that keeps points inside the part of a map of this size that a
 * panel leaves free; cover ({ right } or { bottom }, in px) is the part it lies over.
 */
export function fitPadding({ width, height }, { right = 0, bottom = 0 } = {}) {
    const vertical = marginOf(height - bottom);
    const horizontal = marginOf(width - right);
    return { top: vertical, left: horizontal, right: right + horizontal, bottom: bottom + vertical };
}

function marginOf(freePx) {
    return Math.min(FIT_PADDING_PX, Math.round(freePx * MAX_PADDING_SHARE));
}
