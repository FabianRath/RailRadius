// English, the source catalogue: it has every key, and another language's missing key shows this text. A message is
// a string with {name} placeholders, or forms per plural category (Intl.PluralRules) chosen by its {count}.
export default {
    'language.name': 'English',
    'language.pick': 'Language',

    'board.tagline': 'Where can a train take you?',
    'board.from': 'From',
    'board.searchPlaceholder': 'Search a station',
    'board.changes': 'Changes',
    'board.directOnly': '0 = direct trains only',
    'board.fewerChanges': 'Fewer changes',
    'board.moreChanges': 'More changes',
    'board.maxJourney': 'Max journey',
    'board.anyTime': 'any',
    'board.noTimeLimit': 'Leave empty for no time limit',
    'board.hoursUnit': 'h',
    'board.waitAtChanges': 'Wait at changes',
    'board.stations': 'stations',
    'board.go': 'Go',
    'board.stop': 'Stop',
    'board.maxChanges': 'max {changes}',

    'options.limitWait': 'Limit wait at changes',
    'options.limitWaitSwitch': 'Limit transfer wait time',
    'options.min': 'Min',
    'options.max': 'Max',
    'options.minutesUnit': 'min',
    'options.waitRangeError': 'Min wait must not be above max wait',
    'options.areas': 'Show reach as areas',
    'options.waitRange': '{min}–{max} min',
    'options.waitMax': 'max {duration}',

    'intro.hint': 'Pick a station and a number of transfers: the map shows every station you can reach by train.',
    'intro.dismiss': 'Dismiss hint',
    'notice.updating': 'Updating timetables. Search works again in a moment.',
    'loading.calculating': 'Calculating…',
    'loading.found': { one: '{count} station found', other: '{count} stations found' },
    'loading.elapsed': '{seconds} s',

    'search.noResults': 'No stations found',
    'search.failed': 'Backend connection failed',
    'search.connections': { one: '{count} connection', other: '{count} connections' },

    'status.journeyFailed': 'Could not load the journey to this station',
    'status.linkedStationMissing': 'Station from the link not found',
    'status.searchFailed': 'Search failed: {reason}',
    'status.backendUnreachable': 'Search failed: backend not reachable',
    'status.cancelled': 'Cancelled',
    'status.cancelledPartial': {
        one: 'Cancelled — showing {count} partial result',
        other: 'Cancelled — showing {count} partial results'
    },

    // The search's refusals and failures by the error event's reason; their waitSeconds as {waitSeconds}
    'refusal.INVALID': 'the search request was not valid',
    'refusal.TOO_MANY_SEARCHES': 'too many searches, please try again in {waitSeconds} s',
    'refusal.BUSY': 'too many searches at once, please try again in a minute',
    'refusal.TOO_SLOW': 'this search took too long and was stopped, please try fewer changes or a shorter wait',
    'refusal.FAILED': 'something went wrong on the server, please try again later',

    'journey.panel': 'Connection details',
    'journey.eyebrow': 'Connection',
    'journey.close': 'Close connection details',
    'journey.time': 'Time',
    'journey.station': 'Station',
    'journey.train': 'Train',
    'journey.direct': 'direct',
    'journey.towards': 'towards {headsign}',
    'journey.changeAt': 'Change at {station}',
    'journey.trainNumber': 'Train {number}',
    'journey.noCommonDay': 'No single day on which all these trains run',
    'journey.noCommonDayAt': 'No day on which all these trains run: {train} from {station} runs on none of the days'
        + ' of the trains before it (the days of each train are listed below)',
    'journey.roundTrip': 'Contains a round trip: passes {station} twice',
    'journey.departsDaily': 'Departs daily',
    'journey.departsOn': 'Departs {days}',
    'journey.departsOnDates': 'Departs only {dates}',
    'journey.moreDays': { one: 'and {count} more day', other: 'and {count} more days' },
    'journey.breaksCommonDay': 'no day in common with the trains before',
    'journey.arrivesLater': { one: 'Arrives the next day', other: 'Arrives {count} days later' },
    'journey.laterDay': { one: 'Next day', other: '{count} days later' },

    'changes': { one: '{count} change', other: '{count} changes' },
    'duration.hoursMinutes': '{hours}h {minutes}m',
    'duration.hours': '{hours}h',
    'duration.minutes': '{minutes}m',
    'duration.seconds': '{seconds}s',

    'theme.toLight': 'Switch to light map',
    'theme.toDark': 'Switch to dark map',
    'map.legal': 'Legal notice & privacy',
    'map.zoomIn': 'Zoom in',
    'map.zoomOut': 'Zoom out',

    'about.open': 'About the data',
    'about.title': 'About the data',
    'about.close': 'Close',
    'about.tabAbout': 'About',
    'about.tabSources': 'Sources',
    'about.coverage': 'RailRadius only shows rail connections in the countries listed below, built from the operators\''
        + ' public GTFS timetables. Trains outside these countries, or missing from the data, are not shown.',
    'about.disclaimer': 'Timetables change and the data can be incomplete or out of date, so I can\'t guarantee that a'
        + ' displayed connection exists or runs as shown. Please check with the rail operator before you travel.',
    'about.countries': 'Covered countries',
    'about.countriesUnavailable': 'Country list unavailable',
    'about.legal': 'Legal notice and privacy policy',
    'about.legalPage': 'legal.html',
    'sources.intro': 'Timetables by the publishers below. RailRadius keeps only their rail services, merges stations'
        + ' shared by several timetables and changes nothing else. Map data © OpenStreetMap contributors, map tiles by'
        + ' OpenFreeMap.',
    'sources.compiledBy': 'compiled by',
    'sources.convertedBy': 'converted by',
    'sources.publishedBy': 'published by',
    'sources.termsOfUse': 'terms of use',
    'sources.napLicence': 'NAP licence',
    'country.greatBritain': 'Great Britain',
    'country.northernIreland': 'Northern Ireland'
};
