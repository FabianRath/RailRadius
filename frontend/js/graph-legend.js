// The graph page's legend (#466): the countries of the shown stations with their colours and counts, the largest ones
// and one entry for the others, which opens the full list (#489); for the admin the timetable feeds instead.
import { countriesShown, shortLegend } from './graph-page-rules.js';
import { GRAPH_COLOURS } from './network-graph-canvas.js';
import { fmtNumber, regionName, t } from './i18n.js';
import { escapeHtml } from './util.js';

// With the entry for the others three rows on a phone
const LEGEND_COUNTRIES = 5;

const legend = document.getElementById('graphLegend');

let entries = [];
let isOpen = false;
// The feeds are few, and the rest of them is one entry already, so all are shown
let limit = LEGEND_COUNTRIES;

legend.addEventListener('click', event => {
    if (!event.target.closest('.graph-legend-more')) return;
    isOpen = !isOpen;
    render();
    legend.querySelector('.graph-legend-more').focus();
});

/** Shows the part's countries, or feeds, closed. */
export function showLegend(part, stations, colourOf) {
    entries = part.feeds?.map(({ source, count, colour }) => ({ name: source ?? 'Other feeds', count, colour }))
        ?? countriesShown(stations, part.nodes, colourOf, GRAPH_COLOURS.length).map(({ country, count, colour }) =>
            ({ name: country ? regionName(country) : t('graph.unknownCountry'), country, count, colour }));
    isOpen = false;
    limit = part.feeds ? entries.length : LEGEND_COUNTRIES;
    legend.setAttribute('aria-label', part.feeds ? 'Timetable feeds shown' : t('graph.countries'));
    render();
}

function render() {
    const { top, rest, restCountries, restStations } = shortLegend(entries, limit);
    const more = rest.length === 0 ? '' : '<li><button type="button" class="graph-legend-more" '
        + `aria-expanded="${isOpen}">`
        + (isOpen ? escapeHtml(t('graph.fewerCountries'))
            : `<span>${escapeHtml(t('graph.moreCountries', { count: restCountries }))}</span>`
                + `<span class="legend-count">${fmtNumber(restStations)}</span>`)
        + '</button></li>';
    legend.classList.toggle('is-open', isOpen);
    legend.innerHTML = top.map(entryHtml).join('') + more + (isOpen ? rest.map(entryHtml).join('') : '');
}

function entryHtml({ name, count, colour }) {
    return `<li><span class="graph-swatch graph-swatch-${colour}"></span><span>${escapeHtml(name)}</span>`
        + `<span class="legend-count">${fmtNumber(count)}</span></li>`;
}
