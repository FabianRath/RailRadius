export const THEMES = ['light', 'dark'];

/** The visitor's stored choice wins; without one (or with a stale value) the map starts light. */
export function resolveTheme(storedTheme) {
    return THEMES.includes(storedTheme) ? storedTheme : 'light';
}

export function otherTheme(theme) {
    return theme === 'dark' ? 'light' : 'dark';
}
