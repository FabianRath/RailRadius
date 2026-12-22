// The page's own tooltip (#274), in its font and colours where the browser's `title` tooltip would use the system's.
// One element serves every anchor. It only repeats a text the anchor already gives to assistive technology (such as a
// visible line linked by aria-describedby), so it is hidden from it.
import { tooltipPosition } from './tooltip-rules.js';

let tooltip = null;
let shownFor = null;

/**
 * Shows textOf()'s text by anchor on hover and keyboard focus, while it is not empty; mouse leave, blur and Escape
 * hide it.
 */
export function attachTooltip(anchor, textOf) {
    const show = () => showTooltip(anchor, textOf());
    const hide = () => hideTooltip(anchor);
    anchor.addEventListener('mouseenter', show);
    anchor.addEventListener('focusin', show);
    anchor.addEventListener('mouseleave', hide);
    anchor.addEventListener('focusout', hide);
}

function showTooltip(anchor, text) {
    if (!text) return;
    const element = tooltipElement();
    element.textContent = text;
    element.hidden = false;
    shownFor = anchor;
    const viewport = { width: document.documentElement.clientWidth, height: document.documentElement.clientHeight };
    const { left, top } = tooltipPosition(anchor.getBoundingClientRect(), element.getBoundingClientRect(), viewport);
    element.style.left = `${left}px`;
    element.style.top = `${top}px`;
}

function hideTooltip(anchor) {
    if (shownFor !== anchor) return;
    tooltip.hidden = true;
    shownFor = null;
}

function tooltipElement() {
    if (!tooltip) {
        tooltip = document.createElement('div');
        tooltip.className = 'tooltip';
        tooltip.setAttribute('aria-hidden', 'true');
        tooltip.hidden = true;
        document.body.append(tooltip);
        // Anywhere on the page, as a hovered anchor need not hold the focus; capturing, so a dropdown that closes on
        // the same Escape and stops it there doesn't leave the tooltip behind
        document.addEventListener('keydown', event => {
            if (event.key === 'Escape' && shownFor) hideTooltip(shownFor);
        }, true);
    }
    return tooltip;
}
