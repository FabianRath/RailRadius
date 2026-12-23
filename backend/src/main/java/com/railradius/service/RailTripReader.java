package com.railradius.service;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

import static com.railradius.service.GtfsCsvReader.field;

/** Reads the rail routes and rail trips of one feed from routes.txt, agency.txt and trips.txt. */
@Slf4j
final class RailTripReader {

    private static final int GTFS_ROUTE_TYPE_RAIL = 2;
    // Extended GTFS rail types 100–106: railway, high speed, long distance, inter-regional, car transport,
    // sleeper, regional. Trams (0), subways (1), buses (3, 700+) and urban railways (400) are left out.
    private static final int EXTENDED_RAIL_TYPE_MIN = 100;
    private static final int EXTENDED_RAIL_TYPE_MAX = 106;
    // S-Bahn: thousands of stations, mostly in Germany, are served by nothing else (B6)
    private static final int SUBURBAN_RAILWAY_TYPE = 109;
    // The German feed pads train numbers to six digits ("002310"); operators show them without the zeros
    private static final Pattern LEADING_ZEROS = Pattern.compile("^0+(?=\\d+$)");

    private static final Pattern DIGITS = Pattern.compile("\\d+");
    // trips.txt column a converter writes where only some of a feed's trips are estimated (#259); GTFS readers
    // ignore unknown columns, so the zip stays valid GTFS
    private static final String QUALITY_COLUMN = "railradius_quality";

    /**
     * {@code category} is set only where {@link TrainCategories} prefixes the route's bare train numbers;
     * {@code agencyId} is null where routes.txt leaves it out.
     */
    record RailRoute(String name, String operator, String category, String agencyId) {}

    /** {@code serviceId} and {@code blockId} are the raw IDs from trips.txt, null if missing. */
    record RailTrip(String routeId, String serviceId, TripInfo info, DataQuality quality, String blockId) {}

    private RailTripReader() {}

    /** route ID -> route, for rail routes only. */
    static Map<String, RailRoute> loadRailRoutes(ZipFile zipFile, String source, TrainCategories trainCategories,
                                                 RouteTypes routeTypes, TwoLanguageNames names) throws IOException {
        Map<String, String> agencyNames = loadAgencyNames(zipFile);
        // agency_id may be left out when a feed has a single agency
        String singleAgencyName = agencyNames.size() == 1 ? agencyNames.values().iterator().next() : null;
        Map<String, RailRoute> routes = new HashMap<>();
        Map<Integer, Integer> routeTypeCounts = new HashMap<>();
        int totalRoutes = 0;
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "routes.txt")) {
            int idCol = csv.column("route_id");
            int agencyCol = csv.column("agency_id");
            int shortNameCol = csv.column("route_short_name");
            int longNameCol = csv.column("route_long_name");
            int typeCol = csv.column("route_type");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                totalRoutes++;
                String routeType = field(row, typeCol);
                String agencyId = field(row, agencyCol);
                Integer type = routeType != null
                        ? routeTypes.of(source, agencyId, GtfsCsvReader.parseInt(routeType)) : null;
                if (type != null) {
                    routeTypeCounts.merge(type, 1, Integer::sum);
                    if (!isRail(type)) continue;
                }
                String id = field(row, idCol);
                if (id == null) continue;
                String shortName = field(row, shortNameCol);
                String name = shortName != null ? shortName : field(row, longNameCol);
                String operator = names.english(source,
                        agencyId != null ? agencyNames.get(agencyId) : singleAgencyName);
                String category = type != null
                        ? trainCategories.of(source, operator, type, shortName).orElse(null) : null;
                routes.put(id, new RailRoute(name != null ? name : "Unknown", operator, category, agencyId));
            }
        }
        log.info("  Routes: {} total, {} rail routes selected", totalRoutes, routes.size());
        log.info("  Route type distribution: {}", routeTypeCounts);
        return routes;
    }

    /**
     * Whether routes.txt has a route the loader keeps as rail, with the types {@code route-types.txt} fixes, so a
     * download can be checked without loading it.
     */
    static boolean hasRailRoutes(ZipFile zipFile, String source, RouteTypes routeTypes) throws IOException {
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "routes.txt")) {
            int agencyCol = csv.column("agency_id");
            int typeCol = csv.column("route_type");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String routeType = field(row, typeCol);
                if (routeType == null) return true;
                if (isRail(routeTypes.of(source, field(row, agencyCol), GtfsCsvReader.parseInt(routeType)))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * trip ID -> trip, for trips on the given rail routes only. {@code categoryColumn} is the trips.txt column with
     * the train category, null if the feed has none. A trip's quality is its {@link #QUALITY_COLUMN}, else
     * feedQuality.
     */
    static Map<String, RailTrip> loadRailTrips(ZipFile zipFile, Map<String, RailRoute> railRoutes,
                                               String categoryColumn, DataQuality feedQuality,
                                               String source, TwoLanguageNames names) throws IOException {
        Map<String, RailTrip> trips = new HashMap<>();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "trips.txt")) {
            int routeCol = csv.column("route_id");
            int serviceCol = csv.column("service_id");
            int tripCol = csv.column("trip_id");
            int shortNameCol = csv.column("trip_short_name");
            int headsignCol = csv.column("trip_headsign");
            int categoryCol = categoryColumn != null ? csv.column(categoryColumn) : -1;
            int qualityCol = csv.column(QUALITY_COLUMN);
            int blockCol = csv.column("block_id");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String tripId = field(row, tripCol);
                String routeId = field(row, routeCol);
                RailRoute route = routeId != null ? railRoutes.get(routeId) : null;
                if (tripId == null || route == null) continue;
                String trainNumber = trainNumber(field(row, shortNameCol), field(row, categoryCol), route.category());
                TripInfo info = new TripInfo(trainNumber, names.english(source, field(row, headsignCol)),
                        route.operator());
                String quality = field(row, qualityCol);
                trips.put(tripId, new RailTrip(routeId, field(row, serviceCol), info,
                        quality == null ? feedQuality : DataQuality.parse(quality), field(row, blockCol)));
            }
        }
        return trips;
    }

    private static Map<String, String> loadAgencyNames(ZipFile zipFile) throws IOException {
        Map<String, String> names = new HashMap<>();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "agency.txt")) {
            int idCol = csv.column("agency_id");
            int nameCol = csv.column("agency_name");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String name = field(row, nameCol);
                // agency_id is optional in a feed with a single agency
                if (name != null) names.put(Objects.requireNonNullElse(field(row, idCol), ""), name);
            }
        }
        return names;
    }

    /** A trip's own category comes first; the route's category only goes in front of a bare number. */
    private static String trainNumber(String tripShortName, String tripCategory, String routeCategory) {
        if (tripShortName == null) return null;
        String number = LEADING_ZEROS.matcher(tripShortName).replaceFirst("");
        if (tripCategory != null) return tripCategory + " " + number;
        return routeCategory != null && DIGITS.matcher(number).matches() ? routeCategory + " " + number : number;
    }

    private static boolean isRail(int routeType) {
        return routeType == GTFS_ROUTE_TYPE_RAIL || routeType == SUBURBAN_RAILWAY_TYPE
                || (routeType >= EXTENDED_RAIL_TYPE_MIN && routeType <= EXTENDED_RAIL_TYPE_MAX);
    }
}
