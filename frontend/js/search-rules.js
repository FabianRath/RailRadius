// The From field's rules: what its text stands for, and which result the keyboard marks.

/** Whether the field's text is the chosen station's name; false while none is chosen (chosenName null). */
export function namesChosenStation(text, chosenName) {
    return chosenName !== null && text === chosenName;
}

/**
 * Whether a click into the field selects its whole text rather than setting the cursor: when the field has the focus
 * already, as on a first visit, and still names the chosen station, which typing should replace. A click that brings
 * the focus selects through the focus, and a text being typed stays editable by mouse.
 */
export function clickSelectsAll(hasFocus, text, chosenName) {
    return hasFocus && namesChosenStation(text, chosenName);
}

/**
 * The station a typed text stands for: the first, best match of its search, or none if nothing matches, the search
 * failed (stations null) or the text has changed since it was searched.
 */
export function bestMatch(stations, searchedText, text) {
    return (searchedText === text && stations?.[0]) || null;
}

/** The index marked after an arrow key: step 1 or -1 from the marked one (-1: none), around the ends of the list. */
export function nextMarked(marked, step, count) {
    if (marked < 0) return step > 0 ? 0 : count - 1;
    return (marked + step + count) % count;
}
