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
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

/** Reads the rail part of one feed's zip into a {@link ParsedFeed}, without touching the network. */
@Slf4j
@RequiredArgsConstructor
final class FeedReader {

    private final GtfsStopLoader stopLoader;
    private final GtfsTripLoader tripLoader;

    /** A feed's stops with what the rules for them did; {@code casing} is of all their names. */
    private record Stops(Map<String, GtfsStopLoader.GtfsStop> byId, StopNameTranslations translations,
                         List<AppliedStationOverride> appliedOverrides, Set<String> hidden,
                         Map<String, NotRailRules.Rule> coach, StationNameCasing casing) {}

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
                log.error("  No stops with coordinates! Check stops.txt format");
                return ParsedFeed.unusable(stops.appliedOverrides());
            }
            return build(zipFile, source, clock, stops, trips, todayEpochDay);
        }
    }

    private Trips readTrips(ZipFile zipFile, String source) throws IOException {
        Map<String, RailRoute> routes = tripLoader.loadRoutes(zipFile, source);
        TripFrequencies frequencies = TripFrequencies.load(zipFile);
        RailServices.Counter counter = tripLoader.serviceCounter(routes, source, frequencies);
        Map<String, RailTrip> trips = tripLoader.loadTrips(zipFile, routes, source, counter);
        tripLoader.dropPlaceholderTrips(trips, routes, source);
        Map<String, NotRailRules.Rule> notRail = tripLoader.dropNotRailTrips(trips, routes, source);
        return new Trips(routes, trips, frequencies, counter, notRail);
    }

    private Stops readStops(ZipFile zipFile, String source) throws IOException {
        Map<String, GtfsStopLoader.GtfsStop> stops = stopLoader.load(zipFile);
        StopNameTranslations translations = StopNameTranslations.load(zipFile);
        // Before casing and overrides, which work on the local name
        stopLoader.splitTwoLanguageNames(stops, source, translations);
        tripLoader.warnOfUnknownCutStops(stops, source);
        Map<String, NotRailRules.Rule> coach = tripLoader.coachStops(stops, source);
        List<AppliedStationOverride> appliedOverrides = new ArrayList<>();
        Set<String> hidden = stopLoader.applyOverrides(stops, source, translations, appliedOverrides);
        StationNameCasing casing = StationNameCasing.of(zipFile,
                stops.values().stream().map(GtfsStopLoader.GtfsStop::name).toList());
        return new Stops(stops, translations, appliedOverrides, hidden, coach, casing);
    }

    private ParsedFeed build(ZipFile zipFile, String source, FeedClock clock, Stops stops, Trips trips,
                             int todayEpochDay) throws IOException {
        Map<String, ServiceDays> calendar = ServiceCalendarReader.load(zipFile);
        Optional<FeedTimespan> timespan = FeedTimespan.of(source, calendar, trips.counter().services());
        int minRunningDays = timespan.map(FeedTimespan::validity).map(RareTrainFilter::minRunningDays)
                .orElse(RareTrainFilter.MIN_RUNNING_DAYS);
        if (GtfsCsvReader.findEntry(zipFile, "stop_times.txt").isEmpty()) log.warn("  No stop_times.txt found");
        RailStopTimes stopTimes = RailStopTimes.read(zipFile, trips.byId().keySet(), trips.notRail().keySet());
        // Stations only for the stops these trips call at: most of a large feed's stops are of buses
        Map<String, Station> stations = new HashMap<>();
        Map<String, String> rawToCanonical = stopLoader.buildStations(stops.byId(), stopTimes.stopIds(), source,
                clock, stops.casing(), stops.translations(), stations);
        log.info("  Stop ID mapping: {} raw IDs -> {} canonical IDs",
                rawToCanonical.size(), stations.size());
        Map<String, Set<String>> translatedNames = GtfsStopLoader.translatedNames(
                stops.translations(), stops.byId(), rawToCanonical, stations);
        RareTrainFilter.dropRareTrains(
                stopTimes.firstDepartures(), trips.byId(), calendar, rawToCanonical, minRunningDays);
        List<SeatTransfers.Pair> seatTransfers = SeatTransfers.load(zipFile, source, trips.byId().keySet());
        boolean expired = timespan.isPresent()
                && timespan.get().validity().lastDay().toEpochDay() < todayEpochDay;
        Map<String, ServiceDays> services = expired ? rolling(calendar, timespan.get(), todayEpochDay) : calendar;
        GtfsTripLoader.warnOfUnknownServices(services, trips.byId());
        GtfsTripLoader.FeedTables tables = new GtfsTripLoader.FeedTables(source, clock, trips.routes(), trips.byId(),
                services, rawToCanonical, stations, stops.hidden(), trips.notRail(), stops.coach(),
                new ConcurrentHashMap<>(), trips.frequencies(), expired);
        FeedTrips feedTrips = tripLoader.loadStopTimes(stopTimes, tables, seatTransfers);
        translatedNames.keySet()
                .retainAll(feedTrips.stations().stream().map(Station::getId).collect(Collectors.toSet()));
        return new ParsedFeed(stops.appliedOverrides(), timespan, minRunningDays, feedTrips,
                GtfsTripLoader.removedStations(tables), translatedNames);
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
