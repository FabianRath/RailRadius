// The first-visit hint under the From field: what to fill in and what the map then shows. Once dismissed, it stays
// hidden in this browser.
const DISMISSED_KEY = 'railradius.introHintDismissed';

export function initIntroHint() {
    const firstVisit = !wasDismissed();
    document.getElementById('introHint').hidden = !firstVisit;
    document.getElementById('introHintClose').addEventListener('click', dismissIntroHint);
    // Only with a mouse: on touch screens focusing would open the keyboard over the map
    if (firstVisit && matchMedia('(pointer: fine)').matches) document.getElementById('searchInput').focus();
}

/** Closed by its button or by the first search: either way the user no longer needs it. */
export function dismissIntroHint() {
    document.getElementById('introHint').hidden = true;
    try {
        localStorage.setItem(DISMISSED_KEY, 'true');
    } catch {
        // Storage blocked (private mode): the hint comes back on the next visit
    }
}

function wasDismissed() {
    try {
        return localStorage.getItem(DISMISSED_KEY) !== null;
    } catch {
        return false;
    }
}
