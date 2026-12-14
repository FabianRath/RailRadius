// The info button under the zoom buttons: which countries the data covers, that connections may be wrong, and a
// Sources tab crediting every feed's publisher and licence.
import { fetchCoverage } from './api.js';
import { addMapButton } from './map.js';
import { closeOnBackdropClick, selectTab } from './util.js';
import { getLanguage, regionName, t } from './i18n.js';
import { readQuery } from './query-form.js';
import { requestModeOf } from './query.js';

const dialog = document.getElementById('aboutPanel');
const countryList = document.getElementById('aboutCountries');
const tabs = dialog.querySelectorAll('[data-tab]');
const views = dialog.querySelectorAll('[data-view]');

// The mode whose countries the list shows (#280): undefined for the live network, null before any are loaded
let countriesMode = null;

export function initAbout() {
    const openButton = document.getElementById('aboutOpen');
    addMapButton(openButton);
    openButton.hidden = false;
    openButton.addEventListener('click', () => {
        dialog.showModal();
        const mode = requestModeOf(readQuery());
        if (mode !== countriesMode) loadCountries(mode);
    });
    document.getElementById('aboutClose').addEventListener('click', () => dialog.close());
    closeOnBackdropClick(dialog);
    tabs.forEach(tab => tab.addEventListener('click', () => selectTab(tabs, views, tab.dataset.tab)));
}

async function loadCountries(mode) {
    try {
        const { countries } = await fetchCoverage(mode);
        countryList.replaceChildren(...countries.map(regionName).sort((a, b) => a.localeCompare(b, getLanguage())).map(listItem));
        countriesMode = mode;
    } catch (e) {
        console.error('Coverage request failed:', e);
        countryList.replaceChildren(listItem(t('about.countriesUnavailable')));
    }
}

function listItem(text) {
    const item = document.createElement('li');
    item.textContent = text;
    return item;
}
