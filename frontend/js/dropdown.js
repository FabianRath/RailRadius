// A button that opens a panel: the bar's option cells and the map's language menu.

/** The toggle opens its panel; Escape and a press outside `container` close it. Answers the open/close function. */
export function initDropdown(container, toggle, panel) {
    function setOpen(open) {
        panel.hidden = !open;
        toggle.setAttribute('aria-expanded', String(open));
    }
    toggle.addEventListener('click', () => setOpen(panel.hidden));
    // Listens on the container, so stopPropagation keeps the document-level Escape from also closing the journey
    container.addEventListener('keydown', e => {
        if (e.key !== 'Escape' || panel.hidden) return;
        e.stopPropagation();
        setOpen(false);
        toggle.focus();
    });
    document.addEventListener('pointerdown', e => {
        if (!container.contains(e.target)) setOpen(false);
    });
    return setOpen;
}
