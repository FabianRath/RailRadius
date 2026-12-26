package com.railradius.service;

import com.railradius.service.RailTripReader.RailRoute;

import java.io.IOException;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.zip.ZipFile;

/**
 * How many trains each service of a feed runs a day, by operator: read from routes.txt, trips.txt and frequencies.txt,
 * without the times. It leaves out what the loader drops by route, agency or trip ID, but not the coaches only their
 * stops give away.
 *
 * @param byOperator operator -> raw service ID (null for a trip without one) -> trains per day it runs
 */
record RailServices(Map<String, Map<String, Integer>> byOperator) {

    private static final String UNKNOWN_OPERATOR = "Unknown";

    /** Counts the trips of one feed while trips.txt is read, a repeated trip ID each time. */
    static final class Counter {

        private final Map<String, RailRoute> routes;
        private final Set<String> placeholderTrips;
        private final TripFrequencies frequencies;
        private final Map<String, Map<String, Integer>> byOperator = new HashMap<>();

        /** {@code routes} are the feed's rail routes without those that {@link #withoutDropped} leaves out. */
        Counter(Map<String, RailRoute> routes, Set<String> placeholderTrips, TripFrequencies frequencies) {
            this.routes = routes;
            this.placeholderTrips = placeholderTrips;
            this.frequencies = frequencies;
        }

        /** Returns whether the trip counts. */
        boolean count(String routeId, String tripId, String serviceId) {
            RailRoute route = routes.get(routeId);
            if (route == null || placeholderTrips.contains(tripId)) return false;
            String operator = route.operator() != null ? route.operator() : UNKNOWN_OPERATOR;
            byOperator.computeIfAbsent(operator, k -> new HashMap<>())
                    .merge(serviceId, Math.max(1, frequencies.departuresOf(tripId).size()), Integer::sum);
            return true;
        }

        RailServices services() {
            return new RailServices(byOperator);
        }
    }

    static RailServices read(ZipFile zipFile, String source) throws IOException {
        return read(zipFile, source, (tripId, serviceId) -> {});
    }

    /** Like {@link #read(ZipFile, String)}, handing the raw trip and service ID of every counted row to eachTrip. */
    static RailServices read(ZipFile zipFile, String source, BiConsumer<String, String> eachTrip) throws IOException {
        Counter counter = new Counter(railRoutes(zipFile, source), new PlaceholderTrips().tripsOf(source),
                TripFrequencies.load(zipFile));
        KnownIds routeIds = new KnownIds(counter.routes.keySet());
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "trips.txt")) {
            int routeCol = csv.column("route_id");
            int serviceCol = csv.column("service_id");
            int tripCol = csv.column("trip_id");
            while (csv.next()) {
                int route = csv.indexIn(routeCol, routeIds);
                if (route == KnownIds.UNKNOWN) continue;
                String tripId = csv.text(tripCol);
                String serviceId = csv.text(serviceCol);
                if (tripId != null && counter.count(routeIds.id(route), tripId, serviceId)) {
                    eachTrip.accept(tripId, serviceId);
                }
            }
        }
        return counter.services();
    }

    private static Map<String, RailRoute> railRoutes(ZipFile zipFile, String source) throws IOException {
        Map<String, RailRoute> routes = RailTripReader.loadRailRoutes(zipFile, source, new TrainCategories(),
                new RouteTypes(), new TwoLanguageNames());
        return withoutDropped(routes, source, new NotRailRules(), new PlaceholderTrips());
    }

    /** The rail routes without those a not-rail rule names and those of an agency with placeholder times. */
    static Map<String, RailRoute> withoutDropped(Map<String, RailRoute> routes, String source,
                                                 NotRailRules notRailRules, PlaceholderTrips placeholderTrips) {
        Set<String> placeholderAgencies = placeholderTrips.agenciesOf(source);
        Map<String, RailRoute> kept = new HashMap<>(routes);
        kept.values().removeIf(route -> notRailRules.of(source, route).isPresent()
                || route.agencyId() != null && placeholderAgencies.contains(route.agencyId()));
        return kept;
    }

    /** The trains on each day of {@code validity}; a service that is not in the calendar runs every day. */
    List<Integer> trainsPerDay(Map<String, ServiceDays> calendar, FeedValidity validity) {
        int firstDay = Math.toIntExact(validity.firstDay().toEpochDay());
        int[] perDay = new int[Math.toIntExact(ChronoUnit.DAYS.between(validity.firstDay(), validity.lastDay())) + 1];
        byOperator.values().forEach(services -> services.forEach((serviceId, trains) -> {
            ServiceDays days = calendar.get(serviceId);
            if (days == null) {
                Arrays.setAll(perDay, day -> perDay[day] + trains);
            } else {
                days.epochDays().forEach(day -> perDay[day - firstDay] += trains);
            }
        }));
        return Arrays.stream(perDay).boxed().toList();
    }
}
