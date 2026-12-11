// German. Keys as in en.js, which i18n.test.js checks.
export default {
    'language.name': 'Deutsch',
    'language.pick': 'Sprache',

    'board.tagline': 'Wohin bringt dich ein Zug?',
    'board.from': 'Von',
    'board.searchPlaceholder': 'Bahnhof suchen',
    'board.changes': 'Umstiege',
    'board.directOnly': '0 = nur direkte Züge',
    'board.fewerChanges': 'Weniger Umstiege',
    'board.moreChanges': 'Mehr Umstiege',
    'board.maxJourney': 'Max. Reisezeit',
    'board.anyTime': 'egal',
    'board.noTimeLimit': 'Leer lassen für keine Zeitgrenze',
    'board.hoursUnit': 'h',
    'board.waitAtChanges': 'Umstiegszeit',
    'board.stations': 'Bahnhöfe',
    'board.go': 'Los',
    'board.pickStationFirst': 'Erst einen Bahnhof wählen',
    'board.stop': 'Stopp',
    'board.maxChanges': 'max. {changes}',

    'options.limitWait': 'Umstiegszeit begrenzen',
    'options.limitWaitSwitch': 'Wartezeit beim Umstieg begrenzen',
    'options.min': 'Min.',
    'options.max': 'Max.',
    'options.minutesUnit': 'min',
    'options.waitRangeError': 'Die kürzeste Wartezeit darf nicht über der längsten liegen',
    'options.areas': 'Reichweite als Flächen zeigen',
    'options.waitRange': '{min}–{max} min',
    'options.waitMax': 'max. {duration}',

    'intro.hint': 'Wähle einen Bahnhof und eine Zahl an Umstiegen: Die Karte zeigt jeden Bahnhof, den du mit dem Zug'
        + ' erreichst.',
    'intro.dismiss': 'Hinweis schließen',
    'clickHint.click': 'Klicke auf einen Bahnhof, um zu sehen, wie du hinkommst.',
    'clickHint.tap': 'Tippe auf einen Bahnhof, um zu sehen, wie du hinkommst.',
    'clickHint.dismiss': 'Hinweis schließen',
    'notice.updating': 'Die Fahrpläne werden aktualisiert. Die Suche geht gleich wieder.',
    'loading.calculating': 'Wird berechnet …',
    'loading.found': { one: '{count} Bahnhof gefunden', other: '{count} Bahnhöfe gefunden' },
    'loading.elapsed': '{seconds} s',

    'search.noResults': 'Keine Bahnhöfe gefunden',
    'search.failed': 'Keine Verbindung zum Server',
    'search.connections': { one: '{count} Verbindung', other: '{count} Verbindungen' },

    'status.journeyFailed': 'Die Verbindung zu diesem Bahnhof konnte nicht geladen werden',
    'status.linkedStationMissing': 'Bahnhof aus dem Link nicht gefunden',
    'status.searchFailed': 'Suche fehlgeschlagen: {reason}',
    'status.backendUnreachable': 'Suche fehlgeschlagen: Server nicht erreichbar',
    'status.cancelled': 'Abgebrochen',
    'status.cancelledPartial': {
        one: 'Abgebrochen – {count} Teilergebnis wird gezeigt',
        other: 'Abgebrochen – {count} Teilergebnisse werden gezeigt'
    },

    'refusal.INVALID': 'die Suchanfrage war ungültig',
    'refusal.TOO_MANY_SEARCHES': 'zu viele Suchen, bitte versuche es in {waitSeconds} s noch einmal',
    'refusal.BUSY': 'zu viele Suchen gleichzeitig, bitte versuche es in einer Minute noch einmal',
    'refusal.TOO_SLOW': 'diese Suche hat zu lange gedauert und wurde gestoppt, bitte versuche es mit weniger Umstiegen'
        + ' oder einer kürzeren Wartezeit',
    'refusal.FAILED': 'auf dem Server ist etwas schiefgegangen, bitte versuche es später noch einmal',

    'journey.panel': 'Verbindungsdetails',
    'journey.eyebrow': 'Verbindung',
    'journey.close': 'Verbindungsdetails schließen',
    'journey.time': 'Zeit',
    'journey.station': 'Bahnhof',
    'journey.train': 'Zug',
    'journey.direct': 'direkt',
    'journey.towards': 'Richtung {headsign}',
    'journey.changeAt': 'Umstieg in {station}',
    'journey.trainNumber': 'Zug {number}',
    'journey.noCommonDay': 'Es gibt keinen Tag, an dem alle diese Züge fahren',
    'journey.noCommonDayListed': 'Kein Tag, an dem alle diese Züge fahren: die Fahrtage jedes Zugs stehen unten',
    'journey.roundTrip': 'Enthält eine Schleife: führt zweimal durch {station}',
    'journey.departsDaily': 'Abfahrt täglich',
    'journey.departsOn': 'Abfahrt {days}',
    'journey.departsOnDates': 'Abfahrt nur {dates}',
    'journey.daily': 'Täglich',
    'journey.onlyDates': 'Nur {dates}',
    'journey.moreDays': { one: 'und {count} weiterer Tag', other: 'und {count} weitere Tage' },
    'journey.breaksCommonDay': 'kein gemeinsamer Tag mit den Zügen davor',

    'changes': { one: '{count} Umstieg', other: '{count} Umstiege' },
    'duration.hoursMinutes': '{hours} h {minutes} min',
    'duration.hours': '{hours} h',
    'duration.minutes': '{minutes} min',
    'duration.seconds': '{seconds} s',

    'theme.toLight': 'Zur hellen Karte wechseln',
    'theme.toDark': 'Zur dunklen Karte wechseln',
    'map.legal': 'Impressum & Datenschutz',
    'map.zoomIn': 'Vergrößern',
    'map.zoomOut': 'Verkleinern',

    'about.open': 'Über die Daten',
    'about.title': 'Über die Daten',
    'about.close': 'Schließen',
    'about.tabAbout': 'Über',
    'about.tabSources': 'Quellen',
    'about.coverage': 'RailRadius zeigt nur Bahnverbindungen in den unten aufgeführten Ländern, berechnet aus den'
        + ' öffentlichen GTFS-Fahrplänen der Betreiber. Züge außerhalb dieser Länder oder solche, die in den Daten'
        + ' fehlen, werden nicht gezeigt.',
    'about.disclaimer': 'Fahrpläne ändern sich, und die Daten können unvollständig oder veraltet sein. Ich kann daher'
        + ' nicht garantieren, dass eine gezeigte Verbindung existiert oder so fährt wie angezeigt. Bitte prüfe sie vor'
        + ' der Reise beim Bahnbetreiber.',
    'about.countries': 'Abgedeckte Länder',
    'about.countriesUnavailable': 'Länderliste nicht verfügbar',
    'about.legal': 'Impressum und Datenschutzerklärung',
    'about.legalPage': 'legal-de.html',
    'sources.intro': 'Fahrpläne der unten genannten Herausgeber. RailRadius übernimmt davon nur den Bahnverkehr, führt'
        + ' Bahnhöfe zusammen, die in mehreren Fahrplänen vorkommen, und ändert sonst nichts. Kartendaten ©'
        + ' OpenStreetMap-Mitwirkende, Kartenkacheln von OpenFreeMap.',
    'sources.compiledBy': 'zusammengestellt von',
    'sources.convertedBy': 'konvertiert von',
    'sources.publishedBy': 'veröffentlicht von',
    'sources.termsOfUse': 'Nutzungsbedingungen',
    'sources.napLicence': 'NAP-Lizenz',
    'country.greatBritain': 'Großbritannien',
    'country.northernIreland': 'Nordirland'
};
