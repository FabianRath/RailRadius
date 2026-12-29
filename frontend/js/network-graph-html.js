// What the admin network graph (#325) writes about stations and feeds, as HTML: a suggestion under the station field,
// the hovered station and the legend. DOM-free.

import { icon } from './icons.js';
import { sourceOf } from './network-graph-rules.js';
import { escapeHtml } from './util.js';

// The admin panel stays English, whatever the page's language
const COUNTRY_NAMES = new Intl.DisplayNames(['en'], { type: 'region' });

export function stationItemHtml(node, { name, id }, degree) {
    return `<div class="station-item" data-node="${node}">`
        + `<div class="station-name">${escapeHtml(name)}`
        + ` <span class="country-badge">${escapeHtml(sourceOf(id))}</span></div>`
        + `<div class="station-id">${linkedText(degree)} · ${escapeHtml(id)}</div>`
        + '</div>';
}

/** The station's name, then its country, feed, links and ID. The shown neighbourhood's centre can't be clicked. */
export function stationDescriptionHtml({ name, id, country }, degree, isCentre) {
    const details = [country ? COUNTRY_NAMES.of(country) : 'country unknown', `${sourceOf(id)} feed`,
        linkedText(degree), id];
    if (!isCentre) details.push('click for its neighbourhood');
    return `<strong>${escapeHtml(name)}</strong><br>${details.map(escapeHtml).join(' · ')}`;
}

/** The legend's rows; the feeds without a colour of their own share one, which lists them while `open`. */
export function legendHtml(entries, open) {
    return entries.map(({ source, count, colour, others }) => {
        const countHtml = `<span class="legend-count">${count.toLocaleString()}</span>`;
        const swatch = `<span class="graph-swatch graph-swatch-${colour}"></span>`;
        if (!others) return `<li>${swatch}${escapeHtml(source)}${countHtml}</li>`;
        const row = `<li class="legend-others${open ? ' is-open' : ''}" title="${open ? 'Hide' : 'Show'} `
            + `these feeds">${swatch}${others.length} other ${others.length === 1 ? 'feed' : 'feeds'}`
            + `${icon('chevron-right')}${countHtml}</li>`;
        if (!open) return row;
        return row + others.map(feed => `<li class="legend-other-feed">${escapeHtml(feed.source)}`
            + `<span class="legend-count">${feed.count.toLocaleString()}</span></li>`).join('');
    }).join('');
}

function linkedText(degree) {
    return `${degree} linked ${degree === 1 ? 'station' : 'stations'}`;
}
