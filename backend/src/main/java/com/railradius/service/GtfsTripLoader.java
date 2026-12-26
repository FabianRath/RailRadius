package com.railradius.service;

import com.railradius.dto.RemovedStation;
import com.railradius.model.Station;
import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.service.RailTripReader.RailTrip;
import com.railradius.util.GtfsTime;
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

import static com.railradius.service.GtfsCsvReader.field;
import static com.railradius.service.GtfsCsvReader.intField;

/** Loads rail trips and stop times, applies trip rules, and has {@link FeedTripBuilder} build a feed's trips. */
@Slf4j
public class GtfsTripLoader {

    private static final int STOP_TIMES_PROGRESS_LOG_INTERVAL = 500_000;

    private final TrainCategories trainCategories = new TrainCategories();
    private final FeedQualities feedQualities = new FeedQualities();
    private final RouteTypes routeTypes = new RouteTypes();
    private final TwoLanguageNames twoLanguageNames = new TwoLanguageNames();
    private final PlaceholderTrips placeholderTrips = new PlaceholderTrips();
    private final NotRailRules notRailRules = new NotRailRules();
    private final TrainNumberFeeds trainNumberFeeds = new TrainNumberFeeds();

    record GtfsStopTime(String stopId, int sequence, int arrivalSeconds, int departureSeconds, byte access) {}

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

    Map<String, RailTrip> loadTrips(ZipFile zipFile, Map<String, RailRoute> routes, String source)
            throws IOException {
        return RailTripReader.loadRailTrips(zipFile, routes, trainCategories.columnOf(source).orElse(null),
                feedQualities.of(source), source, twoLanguageNames);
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
        Map<String, NotRailRules.Rule> dropped = new HashMap<>();
        trips.entrySet().removeIf(entry -> {
            RailRoute route = routes.get(entry.getValue().routeId());
            Optional<NotRailRules.Rule> rule = notRailRules.of(source, route);
            rule.ifPresent(r -> dropped.put(entry.getKey(), r));
            return rule.isPresent();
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

    FeedTrips loadStopTimes(ZipFile zipFile, FeedTables tables, int tripBatchSize)
            throws IOException {
        if (GtfsCsvReader.findEntry(zipFile, "stop_times.txt").isEmpty()) {
            log.warn("  No stop_times.txt found");
            return FeedTrips.NONE;
        }
        FeedTripBuilder feedTrips =
                new FeedTripBuilder(tables, notRailRules, trainNumberFeeds.needsBlocks(tables.source()));
        TripRowBatcher<GtfsStopTime> batcher = new TripRowBatcher<>(tripBatchSize, feedTrips::add);
        int railRowsRead = 0;
        int nonRailRowsSkipped = 0;
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "stop_times.txt")) {
            int tripCol = csv.column("trip_id");
            int arrivalCol = csv.column("arrival_time");
            int departureCol = csv.column("departure_time");
            int stopCol = csv.column("stop_id");
            int sequenceCol = csv.column("stop_sequence");
            int pickupCol = csv.column("pickup_type");
            int dropOffCol = csv.column("drop_off_type");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String tripId = field(row, tripCol);
                String stopId = field(row, stopCol);
                if (tripId == null || stopId == null) continue;
                NotRailRules.Rule notRail = tables.notRailTrips().get(tripId);
                if (notRail != null) {
                    tables.notRailStops().putIfAbsent(stopId, notRail);
                    continue;
                }
                if (!tables.trips().containsKey(tripId)) {
                    nonRailRowsSkipped++;
                    continue;
                }
                batcher.add(tripId, new GtfsStopTime(stopId, intField(row, sequenceCol),
                        timeOrNone(field(row, arrivalCol)), timeOrNone(field(row, departureCol)),
                        StopAccess.of(intField(row, pickupCol), intField(row, dropOffCol))));
                if (++railRowsRead % STOP_TIMES_PROGRESS_LOG_INTERVAL == 0) {
                    log.info("  ... {} rail stop_times read ({} non-rail skipped), {} trips buffered",
                            railRowsRead, nonRailRowsSkipped, batcher.bufferedTripCount());
                }
            }
        }
        int edgesAdded = batcher.finish();
        log.info("  Trips: {}, edges: {}", batcher.tripCount(), edgesAdded);
        logCoachTrips(feedTrips.coachTrips(), tables.source());
        return feedTrips.finish(SeatTransfers.load(zipFile, tables.source(), tables.trips().keySet()));
    }

    private static int timeOrNone(String time) {
        return time == null ? UntimedStops.NO_TIME : GtfsTime.parseSeconds(time);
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
