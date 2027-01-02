package com.railradius.service;

import com.railradius.dto.AppliedStationOverride;
import com.railradius.model.Station;
import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.service.RailTripReader.RailTrip;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

/**
 * Reads the rail part of one feed's zip into a {@link ParsedFeed}, without touching the network. {@link
 * ParsedFeedCache} keeps the result, so it may depend only on what {@link FeedKey} holds and on the build day
 * ({@link ParsedFeed.BuildDays}): no other clock, setting or file, which {@code FeedKeyTest} checks as far as it can.
 * It and the classes it uses warn through {@link FeedWarnings}, so that a kept feed still has its warnings.
 */
@Slf4j
@RequiredArgsConstructor
final class FeedReader {

    private final GtfsStopLoader stopLoader;
    private final FeedRules rules = FeedRules.APP;

    /** A feed's stops with what the rules for them did; {@code casing} is of all their names. */
    private record Stops(Map<String, GtfsStopLoader.GtfsStop> byId, StopNameTranslations translations,
                         List<AppliedStationOverride> appliedOverrides, Set<String> hidden,
                         Map<String, NotRailRules.Rule> coach, StationNameCasing casing) {

        /** By raw stop ID, for the stops with a wrong clock only. */
        Map<String, Integer> clockErrorSeconds(int epochDay) {
            return byId.values().stream().filter(stop -> stop.wrongZone() != null)
                    .collect(Collectors.toMap(GtfsStopLoader.GtfsStop::stopId,
                            stop -> stop.clockErrorSeconds(epochDay)));
        }
    }

    /** A feed's rail trips; the counter has also those that rules on trips dropped later. */
    private record Trips(Map<String, RailRoute> routes, Map<String, RailTrip> byId, TripFrequencies frequencies,
                         RailServices.Counter counter, Map<String, NotRailRules.Rule> notRail) {}

    ParsedFeed read(File file, String source, int todayEpochDay) throws IOException {
        try (ZipFile zipFile = new ZipFile(file)) {
            FeedClock clock = FeedClock.read(zipFile, todayEpochDay);
            Trips trips = readTrips(zipFile, source);
            Stops stops = readStops(zipFile, source);
            log.info("  Loaded {} rail routes, {} stops, {} rail trips ({} of not-rail agencies and routes dropped)",
                    trips.routes().size(), stops.byId().size(), trips.byId().size(), trips.notRail().size());
            if (stops.byId().values().stream().noneMatch(GtfsStopLoader::hasCoordinates)) {
                FeedWarnings.error(log, "  No stops with coordinates! Check stops.txt format");
                return ParsedFeed.unusable(stops.appliedOverrides());
            }
            return build(zipFile, source, clock, stops, trips, todayEpochDay);
        }
    }

    private Trips readTrips(ZipFile zipFile, String source) throws IOException {
        Map<String, RailRoute> routes = rules.railRoutes(zipFile, source);
        TripFrequencies frequencies = TripFrequencies.load(zipFile);
        RailServices.Counter counter = rules.counter(routes, source, frequencies);
        Map<String, RailTrip> trips = RailTripReader.loadRailTrips(zipFile, routes,
                rules.categories().columnOf(source).orElse(null), rules.qualities().of(source), source,
                rules.twoLanguageNames(), counter);
        rules.placeholders().dropFrom(trips, routes, source);
        Map<String, NotRailRules.Rule> notRail = rules.notRail().dropTripsFrom(trips, routes, source);
        return new Trips(routes, trips, frequencies, counter, notRail);
    }

    private Stops readStops(ZipFile zipFile, String source) throws IOException {
        Map<String, GtfsStopLoader.GtfsStop> stops = stopLoader.load(zipFile);
        StopNameTranslations translations = StopNameTranslations.load(zipFile);
        // Before casing and overrides, which work on the local name
        stopLoader.splitTwoLanguageNames(stops, source, rules.twoLanguageNames(), translations);
        rules.notRail().warnOfUnknownStops(source, stops.keySet());
        Map<String, NotRailRules.Rule> coach = rules.notRail().coachStops(source, stops.values());
        List<AppliedStationOverride> appliedOverrides = new ArrayList<>();
        Set<String> hidden = stopLoader.applyOverrides(stops, source, translations, appliedOverrides);
        StationNameCasing casing = StationNameCasing.of(zipFile,
                stops.values().stream().map(GtfsStopLoader.GtfsStop::name).toList());
        return new Stops(stops, translations, appliedOverrides, hidden, coach, casing);
    }

    private ParsedFeed build(ZipFile zipFile, String source, FeedClock clock, Stops stops, Trips trips,
                             int todayEpochDay) throws IOException {
        Map<String, ServiceDays> calendar = ServiceCalendarReader.load(zipFile);
        Optional<FeedTimespan> timespan = FeedTimespans.of(source, calendar, trips.counter().services());
        int minRunningDays = timespan.map(FeedTimespan::validity).map(RareTrainFilter::minRunningDays)
                .orElse(RareTrainFilter.MIN_RUNNING_DAYS);
        if (GtfsCsvReader.findEntry(zipFile, "stop_times.txt").isEmpty()) {
            FeedWarnings.warn(log, "  No stop_times.txt found");
        }
        RailStopTimes stopTimes = RailStopTimes.read(zipFile, trips.byId().keySet(), trips.notRail().keySet());
        // Stations only for the stops these trips call at: most of a large feed's stops are of buses
        Map<String, Station> stations = new HashMap<>();
        Map<String, String> rawToCanonical = stopLoader.buildStations(stops.byId(), stopTimes.stopIds(), source,
                clock, stops.casing(), stops.translations(), stations);
        Map<String, Set<String>> translatedNames = GtfsStopLoader.translatedNames(
                stops.translations(), stops.byId(), rawToCanonical, stations);
        RareTrainFilter.dropRareTrains(
                stopTimes.firstDepartures(), trips.byId(), trips.routes(), calendar, rawToCanonical, minRunningDays);
        List<SeatTransfers.Pair> seatTransfers = Stream.concat(
                SeatTransfers.load(zipFile, source, trips.byId().keySet()).stream(),
                rules.throughPlaces().pairs(new ThroughPlaces.Feed(source, stopTimes, trips.byId(), trips.routes(),
                        stops.byId())).stream()).toList();
        // The feed's first day stands for the one it was made on
        Map<String, Integer> clockErrorSeconds = timespan.map(span -> stops.clockErrorSeconds(
                (int) span.validity().firstDay().toEpochDay())).orElse(Map.of());
        boolean expired = timespan.isPresent()
                && timespan.get().validity().lastDay().toEpochDay() < todayEpochDay;
        Map<String, ServiceDays> services = expired ? rolling(calendar, timespan.get(), todayEpochDay) : calendar;
        warnOfUnknownServices(services, trips.byId());
        FeedTripBuilder.FeedTables tables = new FeedTripBuilder.FeedTables(source, clock, trips.routes(),
                trips.byId(), services, rawToCanonical, stations, stops.hidden(), clockErrorSeconds,
                trips.notRail(), stops.coach(), trips.frequencies(), expired);
        FeedTripBuilder.Result built = FeedTripBuilder.build(tables, stopTimes, rules.notRail(),
                rules.numberFeeds().needsBlocks(source), seatTransfers);
        Map<String, Integer> changeMinutes = StationTransferTimes.load(zipFile, rawToCanonical);
        Set<String> tripStations = built.trips().stations().stream().map(Station::getId).collect(Collectors.toSet());
        translatedNames.keySet().retainAll(tripStations);
        changeMinutes.keySet().retainAll(tripStations);
        // Asked after the trips, which the clock moves
        ParsedFeed.BuildDays days = expired || clock.usedToday() ? ParsedFeed.BuildDays.only(todayEpochDay)
                : ParsedFeed.BuildDays.upTo(timespan
                        .map(span -> (int) span.validity().lastDay().toEpochDay()).orElse(Integer.MAX_VALUE));
        return new ParsedFeed(stops.appliedOverrides(), timespan, minRunningDays, built.trips(), built.removed(),
                translatedNames, changeMinutes, days);
    }

    private static void warnOfUnknownServices(Map<String, ServiceDays> services, Map<String, RailTrip> trips) {
        long tripsWithoutService = trips.values().stream()
                .filter(trip -> !services.containsKey(trip.serviceId())).count();
        if (tripsWithoutService > 0) {
            FeedWarnings.warn(log,
                    "  {} of {} rail trips have no service in calendar.txt/calendar_dates.txt; they run every day",
                    tripsWithoutService, trips.size());
        }
    }

    /**
     * An expired feed's calendar as the theoretical mode rides it (#280). The zip in the GTFS directory is the
     * newest download of its feed, so an expired one has no current download.
     */
    private static Map<String, ServiceDays> rolling(Map<String, ServiceDays> calendar, FeedTimespan timespan,
                                                    int todayEpochDay) {
        LocalDate lastDay = timespan.validity().lastDay();
        log.info("  Expired on {}: its last 4 weeks repeat, in the theoretical mode only", lastDay);
        return RollingCalendar.repeated(calendar, (int) lastDay.toEpochDay(), todayEpochDay);
    }
}
