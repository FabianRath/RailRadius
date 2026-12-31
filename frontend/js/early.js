// Before the first paint, so that no page flashes light or English, or jumps, while the modules load: a classic script
// in the head, as the CSP allows no inline one. It shows a stored dark theme at once, leaves out a dismissed intro
// hint, and hides the page until language.js has translated it (css/app.css) if it will not stay English or is not the
// search, which the markup shows until main.js has picked the page, in the same task. Its keys, languages and addresses
// must be those of theme.js, intro-hint.js, language.js, i18n.js and pages.js (test/early.test.js).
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
    // The hint takes room in the bar of a narrow screen: shown or not from the first paint
    if (stored('railradius.introHintDismissed') !== null) root.classList.add('is-intro-dismissed');
    const isKnown = code => code === 'en' || TRANSLATIONS.includes(code);
    const language = [stored('railradius.language'), ...navigator.languages.map(tag => tag.toLowerCase().split('-')[0])]
        .find(isKnown);
    if (TRANSLATIONS.includes(language) || !['/', '/index.html'].includes(location.pathname)) {
        root.classList.add('is-untranslated');
        setTimeout(() => root.classList.remove('is-untranslated'), SHOW_ANYWAY_AFTER_MS);
    }
})();
