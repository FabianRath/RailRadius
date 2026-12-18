// Where the page's own tooltip goes (#274): DOM-free, so node --test can check the geometry.

// Space between the element and its tooltip, and the least between the tooltip and the viewport's edge
export const TOOLTIP_GAP_PX = 6;
export const VIEWPORT_MARGIN_PX = 8;

/**
 * The tooltip's top-left corner, in viewport pixels: centred under the anchor ({ left, top, right, bottom }), above it
 * when there is no room below, and moved sideways and up or down as far as needed to stay inside the viewport
 * ({ width, height }). A tooltip larger than the viewport keeps its top-left corner at the margin.
 */
export function tooltipPosition(anchor, tooltip, viewport) {
    const centred = (anchor.left + anchor.right) / 2 - tooltip.width / 2;
    const below = anchor.bottom + TOOLTIP_GAP_PX;
    const above = anchor.top - TOOLTIP_GAP_PX - tooltip.height;
    const fitsBelow = below + tooltip.height <= viewport.height - VIEWPORT_MARGIN_PX;
    const top = fitsBelow || above < VIEWPORT_MARGIN_PX ? below : above;
    return {
        left: clamp(centred, VIEWPORT_MARGIN_PX, viewport.width - VIEWPORT_MARGIN_PX - tooltip.width),
        top: clamp(top, VIEWPORT_MARGIN_PX, viewport.height - VIEWPORT_MARGIN_PX - tooltip.height)
    };
}

// The lower bound wins when the range is empty: the tooltip is wider or taller than the viewport
function clamp(value, min, max) {
    return Math.max(min, Math.min(value, max));
}
