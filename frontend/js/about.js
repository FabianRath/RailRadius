// The info button under the zoom buttons: which countries the data covers, that connections may be wrong, and a
// Sources tab crediting every feed's publisher and licence.
import { fetchCoverage } from './api.js';
import { closeOnBackdropClick, initTabs } from './util.js';
import { getLanguage, regionName, t } from './i18n.js';
import { readQuery } from './query-form.js';
import { requestModeOf } from './query.js';
import { pageOf } from './pages.js';

const dialog = document.getElementById('aboutPanel');
const countryList = document.getElementById('aboutCountries');
const sourceList = dialog.querySelector('.about-sources');

// The mode whose countries the list shows (#280): undefined for the live network, null before any are loaded
let countriesMode = null;

export function initAbout() {
    const openButton = document.getElementById('aboutOpen');
    sortSources();
    openButton.addEventListener('click', () => {
        dialog.showModal();
        // The other pages show the live network, whatever the search's form says
        const mode = pageOf(location.pathname) === 'search' ? requestModeOf(readQuery()) : undefined;
        if (mode !== countriesMode) loadCountries(mode);
    });
    document.getElementById('aboutClose').addEventListener('click', () => dialog.close());
    closeOnBackdropClick(dialog);
    initTabs(dialog);
}

/** By country in the interface's language: the markup lists them by their English names, publishers of several last. */
function sortSources() {
    const byCountry = [...sourceList.children].filter(item => item.querySelector('b[data-region], b[data-i18n]'));
    const { compare } = new Intl.Collator(getLanguage());
    byCountry.sort((a, b) => compare(countryOf(a), countryOf(b)));
    sourceList.prepend(...byCountry);
}

function countryOf(sourceItem) {
    return sourceItem.querySelector('b').textContent;
}

async function loadCountries(mode) {
    try {
        const { countries } = await fetchCoverage(mode);
        const { compare } = new Intl.Collator(getLanguage());
        countryList.replaceChildren(...countries.map(regionName).sort(compare).map(listItem));
        countriesMode = mode;
    } catch (e) {
        console.error('Coverage request failed:', e);
        // No mode's list is shown any more, so each opening asks again
        countriesMode = null;
        countryList.replaceChildren(listItem(t('about.countriesUnavailable')));
    }
}

function listItem(text) {
    const item = document.createElement('li');
    item.textContent = text;
    return item;
}
