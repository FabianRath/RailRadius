package com.railradius.service;

import com.railradius.dto.RemovedStation;
import com.railradius.model.Station;
import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.service.RailTripReader.RailTrip;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

    /** theoretical: only the theoretical mode rides the feed's trips, as it is expired (#280). */
    record FeedTables(String source, FeedClock clock, Map<String, RailRoute> routes,
                      Map<String, RailTrip> trips, Map<String, ServiceDays> services,
                      Map<String, String> rawToCanonicalService,
                      Map<String, String> rawToCanonicalStop, Map<String, Station> stations,
                      Set<String> hiddenRawStops, Map<String, NotRailRules.Rule> notRailTrips,
                      Map<String, NotRailRules.Rule> coachStops,
                      Map<String, NotRailRules.Rule> notRailStops, TripFrequencies frequencies,
                      boolean theoretical) {}

    Map<String, RailRoute> loadRoutes(ZipFile zipFile, String source) throws IOException {
        return RailTripReader.loadRailRoutes(zipFile, source, trainCategories, routeTypes, twoLanguageNames);
    }

    Map<String, RailTrip> loadTrips(ZipFile zipFile, Map<String, RailRoute> routes, String source,
                                    RailServices.Counter counter) throws IOException {
        return RailTripReader.loadRailTrips(zipFile, routes, trainCategories.columnOf(source).orElse(null),
                feedQualities.of(source), source, twoLanguageNames, counter);
    }

    RailServices.Counter serviceCounter(Map<String, RailRoute> routes, String source, TripFrequencies frequencies) {
        return new RailServices.Counter(RailServices.withoutDropped(routes, source, notRailRules, placeholderTrips),
                placeholderTrips.tripsOf(source), frequencies);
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

    /** How many trips each rule on coach stops dropped; none may mean that the feed marks its buses another way now. */
    private void logCoachTrips(Map<NotRailRules.Rule, Integer> coachTrips, String source) {
        for (NotRailRules.Rule rule : notRailRules.coachStopRules(source)) {
            Integer dropped = coachTrips.get(rule);
            if (dropped == null) {
                log.warn("  not-rail rule {} dropped no trip", rule.text());
            } else {
                log.info("  not-rail rule {} dropped {} trips", rule.text(), dropped);
            }
        }
    }

    Map<String, NotRailRules.Rule> coachStops(Map<String, GtfsStopLoader.GtfsStop> stops, String source) {
        return notRailRules.coachStops(source, stops.values());
    }

    static List<RemovedStation> removedStations(FeedTables tables) {
        List<RemovedStation> removed = new ArrayList<>();
        tables.notRailStops().forEach((rawStopId, rule) -> {
            String canonical = tables.rawToCanonicalStop().get(rawStopId);
            if (canonical == null) return;
            Station station = tables.stations().get(canonical);
            removed.add(RemovedStation.builder()
                    .stopId(canonical)
                    .name(station.getName())
                    .latitude(station.getLatitude())
                    .longitude(station.getLongitude())
                    .rule(rule.text())
                    .group(rule.group())
                    .build());
        });
        return removed;
    }

    static Map<String, String> canonicalServices(Map<String, ServiceDays> services,
                                                 Map<String, RailTrip> trips, String source,
                                                 Map<String, ServiceDays> canonicalServices) {
        Map<String, String> rawToCanonical = new HashMap<>();
        long tripsWithoutService = 0;
        for (RailTrip trip : trips.values()) {
            ServiceDays days = trip.serviceId() != null ? services.get(trip.serviceId()) : null;
            if (days == null) {
                tripsWithoutService++;
                continue;
            }
            String canonical = rawToCanonical.computeIfAbsent(trip.serviceId(), id -> StopIds.of(source, id));
            canonicalServices.put(canonical, days);
        }
        if (tripsWithoutService > 0) {
            log.warn("  {} of {} rail trips have no service in calendar.txt/calendar_dates.txt; they run every day",
                    tripsWithoutService, trips.size());
        }
        return rawToCanonical;
    }

    /** Builds the feed's trips from its rail rows, in batches of tripBatchSize trips. */
    FeedTrips loadStopTimes(RailStopTimes stopTimes, FeedTables tables, int tripBatchSize,
                            List<SeatTransfers.Pair> seatTransfers) {
        FeedTripBuilder feedTrips =
                new FeedTripBuilder(tables, stopTimes, notRailRules, trainNumberFeeds.needsBlocks(tables.source()));
        TripRowBatcher batcher = new TripRowBatcher(tripBatchSize, feedTrips::add);
        stopTimes.replay(tables.trips()::containsKey, batcher, (tripId, stopId) ->
                tables.notRailStops().putIfAbsent(stopId, tables.notRailTrips().get(tripId)));
        int edgesAdded = batcher.finish();
        log.info("  Trips: {}, edges: {}", batcher.tripCount(), edgesAdded);
        logCoachTrips(feedTrips.coachTrips(), tables.source());
        return feedTrips.finish(seatTransfers);
    }

    static FeedTables feedTables(String source, FeedClock clock, Map<String, RailRoute> routes,
                                 Map<String, RailTrip> trips, Map<String, ServiceDays> services,
                                 Map<String, String> rawToCanonicalService,
                                 Map<String, String> rawToCanonicalStop, Map<String, Station> stations,
                                 Set<String> hiddenRawStops, Map<String, NotRailRules.Rule> notRailTrips,
                                 Map<String, NotRailRules.Rule> coachStops,
                                 Map<String, NotRailRules.Rule> notRailStops, TripFrequencies frequencies,
                                 boolean theoretical) {
        return new FeedTables(source, clock, routes, trips, services, rawToCanonicalService, rawToCanonicalStop,
                stations, hiddenRawStops, notRailTrips, coachStops, notRailStops, frequencies,
                theoretical);
    }
}
