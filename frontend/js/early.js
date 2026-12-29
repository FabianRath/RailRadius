// Before the first paint, so that no page flashes light or English while the modules load: a classic script in the
// head, as the CSP allows no inline one. It shows a stored dark theme at once, and hides the page until language.js
// has translated it (css/app.css) if it will not stay English. Its keys and languages must be those of theme.js,
// language.js and i18n.js (test/early.test.js).
(function () {
    // A page whose modules fail to load shows in English after all
    const SHOW_ANYWAY_AFTER_MS = 3000;
    const TRANSLATIONS = ['de'];
    const stored = key => {
        try {
            return localStorage.getItem(key);
        } catch {
            return null;
        }
    };
    const root = document.documentElement;
    if (stored('railradius.theme') === 'dark') root.dataset.theme = 'dark';
    const isKnown = code => code === 'en' || TRANSLATIONS.includes(code);
    const language = [stored('railradius.language'), ...navigator.languages.map(tag => tag.toLowerCase().split('-')[0])]
        .find(isKnown);
    if (TRANSLATIONS.includes(language)) {
        root.classList.add('is-untranslated');
        setTimeout(() => root.classList.remove('is-untranslated'), SHOW_ANYWAY_AFTER_MS);
    }
})();
