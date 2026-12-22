package com.railradius.service;

import com.railradius.service.RailTripReader.RailRoute;

import java.io.IOException;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;

import static com.railradius.service.GtfsCsvReader.field;

/**
 * How many trains each service of a feed runs a day, by operator: read from routes.txt, trips.txt and frequencies.txt,
 * without the times. It leaves out what the loader drops by route, agency or trip ID, but not the coaches only their
 * stops give away.
 *
 * @param byOperator operator -> raw service ID (null for a trip without one) -> trains per day it runs
 */
record RailServices(Map<String, Map<String, Integer>> byOperator) {

    private static final String UNKNOWN_OPERATOR = "Unknown";

    static RailServices read(ZipFile zipFile, String source) throws IOException {
        Map<String, RailRoute> routes = railRoutes(zipFile, source);
        Set<String> placeholderTrips = new PlaceholderTrips().tripsOf(source);
        TripFrequencies frequencies = TripFrequencies.load(zipFile, tripId -> true);
        Map<String, Map<String, Integer>> byOperator = new HashMap<>();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "trips.txt")) {
            int routeCol = csv.column("route_id");
            int serviceCol = csv.column("service_id");
            int tripCol = csv.column("trip_id");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String routeId = field(row, routeCol);
                String tripId = field(row, tripCol);
                RailRoute route = routeId != null ? routes.get(routeId) : null;
                if (route == null || tripId == null || placeholderTrips.contains(tripId)) continue;
                String operator = route.operator() != null ? route.operator() : UNKNOWN_OPERATOR;
                int trains = Math.max(1, frequencies.departuresOf(tripId).size());
                byOperator.computeIfAbsent(operator, k -> new HashMap<>())
                        .merge(field(row, serviceCol), trains, Integer::sum);
            }
        }
        return new RailServices(byOperator);
    }

    private static Map<String, RailRoute> railRoutes(ZipFile zipFile, String source) throws IOException {
        Map<String, RailRoute> routes = RailTripReader.loadRailRoutes(zipFile, source, new TrainCategories(),
                new RouteTypes(), new TwoLanguageNames());
        NotRailRules notRailRules = new NotRailRules();
        Set<String> placeholderAgencies = new PlaceholderTrips().agenciesOf(source);
        routes.values().removeIf(route -> notRailRules.of(source, route).isPresent()
                || route.agencyId() != null && placeholderAgencies.contains(route.agencyId()));
        return routes;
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
