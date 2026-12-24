package com.railradius.service;

import com.railradius.dto.RemovedStation;
import com.railradius.model.Connection;
import com.railradius.model.Station;
import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.service.RailTripReader.RailTrip;
import com.railradius.util.Coordinates;
import com.railradius.util.GtfsTime;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipFile;

import static com.railradius.service.GtfsCsvReader.field;
import static com.railradius.service.GtfsCsvReader.intField;

/** Loads rail trips and stop times, applies trip rules, and builds a feed's parsed trips and edges. */
@Slf4j
public class GtfsTripLoader {

    private static final int STOP_TIMES_PROGRESS_LOG_INTERVAL = 500_000;
    private static final String PART_SEPARATOR = "@";
    private static final String CUT_SEPARATOR = "~";
    private static final String HEADWAY_SEPARATOR = "~h";
    private static final int MAX_TOO_FAST_HOPS = 2;

    private final TrainCategories trainCategories = new TrainCategories();
    private final FeedQualities feedQualities = new FeedQualities();
    private final RouteTypes routeTypes = new RouteTypes();
    private final TwoLanguageNames twoLanguageNames = new TwoLanguageNames();
    private final PlaceholderTrips placeholderTrips = new PlaceholderTrips();
    private final NotRailRules notRailRules = new NotRailRules();

    record GtfsStopTime(String stopId, int sequence, int arrivalSeconds, int departureSeconds, byte access) {}

    record FeedTables(String source, FeedClock clock, Map<String, RailRoute> routes,
                      Map<String, RailTrip> trips, Map<String, ServiceDays> services,
                      Map<String, String> rawToCanonicalService,
                      Map<String, String> rawToCanonicalStop, Map<String, Station> stations,
                      Set<String> hiddenRawStops, Map<String, NotRailRules.Rule> notRailTrips,
                      Map<String, NotRailRules.Rule> coachStops,
                      Map<String, NotRailRules.Rule> notRailStops, TripFrequencies frequencies) {}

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

    List<ParsedFeed.Trip> loadStopTimes(ZipFile zipFile, FeedTables tables, int tripBatchSize)
            throws IOException {
        if (GtfsCsvReader.findEntry(zipFile, "stop_times.txt").isEmpty()) {
            log.warn("  No stop_times.txt found");
            return List.of();
        }
        List<ParsedFeed.Trip> parsedTrips = new ArrayList<>();
        Map<NotRailRules.Rule, Integer> coachTrips = new HashMap<>();
        TripRowBatcher<GtfsStopTime> batcher = new TripRowBatcher<>(tripBatchSize,
                stopTimesByTrip -> addTrips(stopTimesByTrip, tables, parsedTrips, coachTrips));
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
        logCoachTrips(coachTrips, tables.source());
        WrongTimes.dropTrips(parsedTrips, tables.stations());
        return parsedTrips;
    }

    private int addTrips(Map<String, List<GtfsStopTime>> stopTimesByTrip, FeedTables tables,
                         List<ParsedFeed.Trip> parsedTrips, Map<NotRailRules.Rule, Integer> coachTrips) {
        EdgeCounts counts = new EdgeCounts();
        for (Map.Entry<String, List<GtfsStopTime>> tripEntry : stopTimesByTrip.entrySet()) {
            List<GtfsStopTime> stopTimes = tripEntry.getValue();
            stopTimes.removeIf(st -> tables.hiddenRawStops().contains(st.stopId()));
            Optional<NotRailRules.Rule> coach = coachRule(stopTimes, tables);
            if (coach.isPresent()) {
                coachTrips.merge(coach.get(), 1, Integer::sum);
                stopTimes.forEach(st -> tables.notRailStops().putIfAbsent(st.stopId(), coach.get()));
                continue;
            }
            stopTimes.sort(Comparator.comparingInt(GtfsStopTime::sequence));
            stopTimes = withUntimedStopsFilled(stopTimes, tables);
            takeDayOffLateArrivals(stopTimes);
            if (hasPlaceholderTimes(stopTimes, tables)) {
                counts.droppedTooFast++;
                log.debug("  Dropped trip {}: placeholder times, hops faster than any train", tripEntry.getKey());
                continue;
            }
            List<List<GtfsStopTime>> parts = cutAtNotRailStops(stopTimes, tables);
            String tripId = StopIds.of(tables.source(), tripEntry.getKey());
            List<Integer> departures = tables.frequencies().departuresOf(tripEntry.getKey());
            for (int i = 0; i < parts.size(); i++) {
                String partId = parts.size() == 1 ? tripId : tripId + CUT_SEPARATOR + (i + 1);
                RailTrip trip = tables.trips().get(tripEntry.getKey());
                if (departures.isEmpty()) {
                    addTrip(trip, partId, parts.get(i), tables, counts, parsedTrips);
                    continue;
                }
                int firstDepartureSeconds = stopTimes.getFirst().departureSeconds();
                for (int departureSeconds : departures) {
                    addTrip(trip, partId + HEADWAY_SEPARATOR + departureSeconds,
                            shifted(parts.get(i), departureSeconds - firstDepartureSeconds), tables, counts,
                            parsedTrips);
                }
            }
        }
        if (counts.droppedTooFast > 0) {
            log.warn("  Batch: {} trips dropped for placeholder times (hops faster than any train)",
                    counts.droppedTooFast);
        }
        if (counts.skippedNoMapping > 0 || counts.skippedSelfLoop > 0) {
            log.warn("  Batch: {} edges added, {} skipped (no mapping), {} skipped (self-loop)",
                    counts.added, counts.skippedNoMapping, counts.skippedSelfLoop);
        }
        return counts.added;
    }

    private static final class EdgeCounts {
        private int added;
        private int skippedNoMapping;
        private int skippedSelfLoop;
        private int droppedTooFast;
    }

    private static int timeOrNone(String time) {
        return time == null ? UntimedStops.NO_TIME : GtfsTime.parseSeconds(time);
    }

    private static List<GtfsStopTime> withUntimedStopsFilled(List<GtfsStopTime> stopTimes, FeedTables tables) {
        if (stopTimes.stream().noneMatch(st -> st.arrivalSeconds() == UntimedStops.NO_TIME
                || st.departureSeconds() == UntimedStops.NO_TIME)) return stopTimes;
        int[] arrivals = stopTimes.stream().mapToInt(GtfsStopTime::arrivalSeconds).toArray();
        int[] departures = stopTimes.stream().mapToInt(GtfsStopTime::departureSeconds).toArray();
        double[] gapMeters = new double[stopTimes.size()];
        for (int i = 1; i < stopTimes.size(); i++) {
            double meters = hopMeters(stopTimes, i, tables);
            if (!Double.isNaN(meters)) gapMeters[i] = meters;
        }
        UntimedStops.fill(arrivals, departures, gapMeters);
        List<GtfsStopTime> filled = new ArrayList<>();
        for (int i = 0; i < stopTimes.size(); i++) {
            if (arrivals[i] == UntimedStops.NO_TIME) continue;
            GtfsStopTime st = stopTimes.get(i);
            filled.add(new GtfsStopTime(st.stopId(), st.sequence(), arrivals[i], departures[i], st.access()));
        }
        return filled;
    }

    /**
     * China's feed gives the arrival of some trains that stand at a station over midnight a day too late (47:50, then
     * a departure at 24:09), which would make every journey past that stop a day longer. An arrival after its own
     * departure loses a day if it then lies between the departure of the stop before and its own.
     */
    private static void takeDayOffLateArrivals(List<GtfsStopTime> stopTimes) {
        for (int i = 1; i < stopTimes.size(); i++) {
            GtfsStopTime st = stopTimes.get(i);
            int dayEarlier = st.arrivalSeconds() - GtfsTime.SECONDS_PER_DAY;
            if (st.arrivalSeconds() > st.departureSeconds() && dayEarlier <= st.departureSeconds()
                    && dayEarlier >= stopTimes.get(i - 1).departureSeconds()) {
                stopTimes.set(i, new GtfsStopTime(st.stopId(), st.sequence(), dayEarlier, st.departureSeconds(),
                        st.access()));
            }
        }
    }

    private static boolean hasPlaceholderTimes(List<GtfsStopTime> stopTimes, FeedTables tables) {
        int tooFastHops = 0;
        for (int i = 1; i < stopTimes.size(); i++) {
            double distanceMeters = hopMeters(stopTimes, i, tables);
            if (Double.isNaN(distanceMeters)) continue;
            int seconds = stopTimes.get(i).arrivalSeconds() - stopTimes.get(i - 1).departureSeconds();
            if (StationSanity.fasterThanAnyTrain(distanceMeters, seconds) && ++tooFastHops > MAX_TOO_FAST_HOPS) {
                return true;
            }
        }
        return false;
    }

    private static double hopMeters(List<GtfsStopTime> stopTimes, int i, FeedTables tables) {
        Station from = tables.stations().get(tables.rawToCanonicalStop().get(stopTimes.get(i - 1).stopId()));
        Station to = tables.stations().get(tables.rawToCanonicalStop().get(stopTimes.get(i).stopId()));
        if (from == null || to == null) return Double.NaN;
        return Coordinates.distanceMeters(from.getLatitude(), from.getLongitude(), to.getLatitude(), to.getLongitude());
    }

    private List<List<GtfsStopTime>> cutAtNotRailStops(List<GtfsStopTime> stopTimes, FeedTables tables) {
        Map<String, NotRailRules.Rule> cutStops = notRailRules.cutStops(tables.source());
        List<List<GtfsStopTime>> parts = new ArrayList<>();
        List<GtfsStopTime> part = new ArrayList<>();
        for (GtfsStopTime st : stopTimes) {
            NotRailRules.Rule stopRule = cutStops.get(st.stopId());
            if (stopRule != null) {
                tables.notRailStops().putIfAbsent(st.stopId(), stopRule);
                if (part.size() >= 2) parts.add(part);
                part = new ArrayList<>();
                continue;
            }
            Optional<NotRailRules.Rule> edgeRule = part.isEmpty() ? Optional.empty()
                    : notRailRules.cutBetween(tables.source(), part.getLast().stopId(), st.stopId());
            if (edgeRule.isPresent()) {
                tables.notRailStops().putIfAbsent(part.getLast().stopId(), edgeRule.get());
                tables.notRailStops().putIfAbsent(st.stopId(), edgeRule.get());
                if (part.size() >= 2) parts.add(part);
                part = new ArrayList<>();
            }
            part.add(st);
        }
        if (part.size() >= 2) parts.add(part);
        return parts;
    }

    private static List<GtfsStopTime> shifted(List<GtfsStopTime> stopTimes, int shiftSeconds) {
        return stopTimes.stream().map(st -> new GtfsStopTime(st.stopId(), st.sequence(),
                st.arrivalSeconds() + shiftSeconds, st.departureSeconds() + shiftSeconds, st.access())).toList();
    }

    private static void addTrip(RailTrip trip, String tripId, List<GtfsStopTime> stopTimes, FeedTables tables,
                                EdgeCounts counts, List<ParsedFeed.Trip> parsedTrips) {
        if (stopTimes.size() < 2) return;
        List<GtfsStopTime> mapped = stopTimes.stream()
                .filter(st -> tables.rawToCanonicalStop().containsKey(st.stopId())).toList();
        List<String> stopSequence = new ArrayList<>();
        mapped.forEach(st -> stopSequence.add(tables.rawToCanonicalStop().get(st.stopId())));
        if (stopSequence.size() < 2) return;
        List<Connection> connections = new ArrayList<>();
        for (int i = 0; i < mapped.size() - 1; i++) {
            GtfsStopTime from = mapped.get(i);
            GtfsStopTime to = mapped.get(i + 1);
            String fromCanonical = tables.rawToCanonicalStop().get(from.stopId());
            String toCanonical = tables.rawToCanonicalStop().get(to.stopId());
            if (fromCanonical == null || toCanonical == null) {
                counts.skippedNoMapping++;
                continue;
            }
            if (fromCanonical.equals(toCanonical)) {
                counts.skippedSelfLoop++;
                continue;
            }
            connections.add(Connection.builder()
                    .tripId(tripId)
                    .routeName(tables.routes().get(trip.routeId()).name())
                    .fromStopId(fromCanonical)
                    .toStopId(toCanonical)
                    .departureTimeSeconds(from.departureSeconds())
                    .arrivalTimeSeconds(to.arrivalSeconds())
                    .build());
            counts.added++;
        }
        addOnReferenceClock(new ParsedFeed.Trip(tripId, stopSequence, accessOf(mapped), trip.info(),
                tables.rawToCanonicalService().get(trip.serviceId()), trip.quality(), connections), tables,
                parsedTrips);
    }

    private static byte[] accessOf(List<GtfsStopTime> stopTimes) {
        if (stopTimes.stream().allMatch(st -> st.access() == StopAccess.OPEN)) return StopAccess.ALL_OPEN;
        byte[] access = new byte[stopTimes.size()];
        for (int stop = 0; stop < access.length; stop++) access[stop] = stopTimes.get(stop).access();
        return access;
    }

    private static void addOnReferenceClock(ParsedFeed.Trip trip, FeedTables tables,
                                            List<ParsedFeed.Trip> parsedTrips) {
        ServiceDays days = trip.serviceId() != null ? tables.services().get(trip.serviceId()) : ServiceDays.EVERY_DAY;
        int earliestSeconds = trip.connections().stream()
                .mapToInt(c -> Math.min(c.getDepartureTimeSeconds(), c.getArrivalTimeSeconds())).min().orElse(0);
        List<FeedClock.Part> parts = tables.clock().parts(days, earliestSeconds);
        for (FeedClock.Part part : parts) {
            if (part.shiftSeconds() == 0 && part.days() == days) {
                parsedTrips.add(trip);
                continue;
            }
            String tripId = parts.size() == 1 ? trip.tripId() : trip.tripId() + PART_SEPARATOR + part.shiftSeconds();
            parsedTrips.add(new ParsedFeed.Trip(tripId, trip.stopIds(), trip.access(), trip.info(),
                    partServiceId(trip.serviceId(), days, part, tables.services()), trip.quality(),
                    shifted(trip.connections(), tripId, part.shiftSeconds())));
        }
    }

    private static String partServiceId(String serviceId, ServiceDays ownDays, FeedClock.Part part,
                                        Map<String, ServiceDays> services) {
        if (serviceId == null || part.days() == ownDays) return serviceId;
        String shiftedId = serviceId + PART_SEPARATOR + part.shiftSeconds();
        // Two trips of one service can move by the same on other days, as the hour they leave decides which run a day
        // earlier
        String partId = shiftedId;
        for (int other = 2; !services.computeIfAbsent(partId, id -> part.days()).isSameAs(part.days()); other++) {
            partId = shiftedId + PART_SEPARATOR + other;
        }
        return partId;
    }

    private static List<Connection> shifted(List<Connection> connections, String tripId, int shiftSeconds) {
        return connections.stream().map(c -> Connection.builder()
                .tripId(tripId)
                .routeName(c.getRouteName())
                .fromStopId(c.getFromStopId())
                .toStopId(c.getToStopId())
                .departureTimeSeconds(c.getDepartureTimeSeconds() + shiftSeconds)
                .arrivalTimeSeconds(c.getArrivalTimeSeconds() + shiftSeconds)
                .build()).toList();
    }

    private static Optional<NotRailRules.Rule> coachRule(List<GtfsStopTime> stopTimes, FeedTables tables) {
        return stopTimes.stream().map(st -> tables.coachStops().get(st.stopId())).filter(Objects::nonNull)
                .findFirst();
    }

    static FeedTables feedTables(String source, FeedClock clock, Map<String, RailRoute> routes,
                                 Map<String, RailTrip> trips, Map<String, ServiceDays> services,
                                 Map<String, String> rawToCanonicalService,
                                 Map<String, String> rawToCanonicalStop, Map<String, Station> stations,
                                 Set<String> hiddenRawStops, Map<String, NotRailRules.Rule> notRailTrips,
                                 Map<String, NotRailRules.Rule> coachStops,
                                 Map<String, NotRailRules.Rule> notRailStops, TripFrequencies frequencies) {
        return new FeedTables(source, clock, routes, trips, services, rawToCanonicalService, rawToCanonicalStop,
                stations, hiddenRawStops, notRailTrips, coachStops, notRailStops, frequencies);
    }
}
