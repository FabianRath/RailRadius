// PROTOTYPE: the few new words in both languages, so German labels show their real width.
import { getLanguage } from '../js/i18n.js';

const TEXTS = {
    en: {
        search: 'Search', landscape: 'Landscape', graph: 'Graph',
        searchHint: 'Where can a train take you?',
        landscapeHint: 'Where do the most trains run?',
        graphHint: 'How does it all connect?',
        findStation: 'Find a station', height: 'Mountain height', trainsPerDay: 'Trains per day',
        wholeMap: 'Whole map', linksAway: 'Links away', wholeNetwork: 'Whole network', stations: 'stations',
        noStation: 'No station matches', edit: 'Change the search', views: 'Pages',
        trains: count => `${count} trains a day`, linked: count => `${count} linked stations`, others: 'Others',
    },
    de: {
        search: 'Suche', landscape: 'Landschaft', graph: 'Graph',
        searchHint: 'Wohin bringt dich ein Zug?',
        landscapeHint: 'Wo fahren die meisten Züge?',
        graphHint: 'Wie hängt alles zusammen?',
        findStation: 'Bahnhof finden', height: 'Berghöhe', trainsPerDay: 'Züge pro Tag',
        wholeMap: 'Ganze Karte', linksAway: 'Halte entfernt', wholeNetwork: 'Ganzes Netz', stations: 'Bahnhöfe',
        noStation: 'Kein Bahnhof passt', edit: 'Suche ändern', views: 'Seiten',
        trains: count => `${count} Züge am Tag`, linked: count => `${count} verbundene Bahnhöfe`, others: 'Andere',
    },
};

export const say = key => (TEXTS[getLanguage()] ?? TEXTS.en)[key];
