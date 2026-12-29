package com.railradius.service;

import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.service.RailTripReader.RailTrip;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;

/** Loads rail trips, applies trip rules, and has {@link FeedTripBuilder} build a feed's trips. */
@Slf4j
public class GtfsTripLoader {

    private final TrainCategories trainCategories = new TrainCategories();
    private final FeedQualities feedQualities = new FeedQualities();
    private final RouteTypes routeTypes = new RouteTypes();
    private final TwoLanguageNames twoLanguageNames = new TwoLanguageNames();
    private final PlaceholderTrips placeholderTrips = new PlaceholderTrips();
    private final NotRailRules notRailRules = new NotRailRules();
    private final TrainNumberFeeds trainNumberFeeds = new TrainNumberFeeds();

    Map<String, RailRoute> loadRoutes(ZipFile zipFile, String source) throws IOException {
        return RailTripReader.loadRailRoutes(zipFile, source, trainCategories, routeTypes, twoLanguageNames);
    }

    Map<String, RailTrip> loadTrips(ZipFile zipFile, Map<String, RailRoute> routes, String source,
                                    RailServices.Counter counter) throws IOException {
        return RailTripReader.loadRailTrips(zipFile, routes, trainCategories.columnOf(source).orElse(null),
                feedQualities.of(source), source, twoLanguageNames, counter);
    }

    RailServices.Counter serviceCounter(Map<String, RailRoute> routes, String source, TripFrequencies frequencies) {
        return RailServices.Counter.of(routes, source, notRailRules, placeholderTrips, frequencies);
    }

    void dropPlaceholderTrips(Map<String, RailTrip> trips, Map<String, RailRoute> routes, String source) {
        Set<String> namedTrips = placeholderTrips.tripsOf(source);
        Set<String> agencies = placeholderTrips.agenciesOf(source);
        if (namedTrips.isEmpty() && agencies.isEmpty()) return;
        int before = trips.size();
        List<String> unknown = namedTrips.stream().filter(tripId -> trips.remove(tripId) == null).sorted().toList();
        trips.values().removeIf(trip -> agencies.contains(routes.get(trip.routeId()).agencyId()));
        log.info("  Dropped {} trips with placeholder times (placeholder-trips.txt)", before - trips.size());
        if (!unknown.isEmpty()) log.warn("  placeholder-trips.txt names trips the feed lacks: {}", unknown);
    }

    Map<String, NotRailRules.Rule> dropNotRailTrips(Map<String, RailTrip> trips,
                                                     Map<String, RailRoute> routes, String source) {
        Map<String, NotRailRules.Rule> ruleByRoute = new HashMap<>();
        routes.forEach((routeId, route) ->
                notRailRules.of(source, route).ifPresent(rule -> ruleByRoute.put(routeId, rule)));
        Map<String, NotRailRules.Rule> dropped = new HashMap<>();
        if (ruleByRoute.isEmpty()) return dropped;
        trips.entrySet().removeIf(entry -> {
            NotRailRules.Rule rule = ruleByRoute.get(entry.getValue().routeId());
            if (rule != null) dropped.put(entry.getKey(), rule);
            return rule != null;
        });
        return dropped;
    }

    void warnOfUnknownCutStops(Map<String, GtfsStopLoader.GtfsStop> stops, String source) {
        List<String> unknown = notRailRules.namedStops(source).stream()
                .filter(stopId -> !stops.containsKey(stopId)).sorted().toList();
        if (!unknown.isEmpty()) {
            log.warn("  {} stop(s) that not-rail rules name are not in the feed: {}", unknown.size(), unknown);
        }
    }

    Map<String, NotRailRules.Rule> coachStops(Map<String, GtfsStopLoader.GtfsStop> stops, String source) {
        return notRailRules.coachStops(source, stops.values());
    }

    static void warnOfUnknownServices(Map<String, ServiceDays> services, Map<String, RailTrip> trips) {
        long tripsWithoutService = trips.values().stream()
                .filter(trip -> !services.containsKey(trip.serviceId())).count();
        if (tripsWithoutService > 0) {
            log.warn("  {} of {} rail trips have no service in calendar.txt/calendar_dates.txt; they run every day",
                    tripsWithoutService, trips.size());
        }
    }

    /** Builds the feed's trips from the rows of its rail trips. */
    FeedTripBuilder.Result buildTrips(RailStopTimes stopTimes, FeedTripBuilder.FeedTables tables,
                                      List<SeatTransfers.Pair> seatTransfers) {
        return FeedTripBuilder.build(tables, stopTimes, notRailRules,
                trainNumberFeeds.needsBlocks(tables.source()), seatTransfers);
    }
}
