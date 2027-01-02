package com.railradius.service;

import com.railradius.dto.RemovedStation;
import com.railradius.model.Station;
import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.service.RailTripReader.RailTrip;
import com.railradius.util.GtfsTime;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Makes a feed's {@link FeedTrips} of its stop times, trip by trip: drops coaches and trips with placeholder times,
 * fills blank times, cuts trips where they leave the railway, runs them at their headways and moves their times onto
 * the reference clock.
 */
@Slf4j
final class FeedTripBuilder {

    private static final String CUT_SEPARATOR = "~";
    private static final String HEADWAY_SEPARATOR = "~h";

    /** theoretical: only the theoretical mode rides the feed's trips, as it is expired (#280). */
    record FeedTables(String source, FeedClock clock, Map<String, RailRoute> routes,
                      Map<String, RailTrip> trips, Map<String, ServiceDays> services,
                      Map<String, String> rawToCanonicalStop, Map<String, Station> stations,
                      Set<String> hiddenRawStops, Map<String, Integer> clockErrorSeconds,
                      Map<String, NotRailRules.Rule> notRailTrips,
                      Map<String, NotRailRules.Rule> coachStops, TripFrequencies frequencies,
                      boolean theoretical) {}

    /** The feed's trips, and the stations that only dropped trips served. */
    record Result(FeedTrips trips, List<RemovedStation> removed) {}

    private record ClockMove(ServiceDays days, int earliestSeconds) {}

    private final FeedTables tables;
    private final RailStopTimes rows;
    private final NotRailRules notRailRules;
    private final boolean keepsVehicleRuns;
    private final Map<String, NotRailRules.Rule> cutStops;
    private final Set<String> cutEdgeStops;
    private final boolean movesTimes;
    // By their numbers in the rows
    private final TripStopTimes.Stop[] stops;
    private final Map<String, Integer> stationNumbers = new HashMap<>();
    private final List<Station> stations = new ArrayList<>();
    private final Map<ClockMove, List<FeedClock.Part>> clockParts = new HashMap<>();
    private final TripColumns columns = new TripColumns();
    private final Map<NotRailRules.Rule, Integer> coachTrips = new HashMap<>();
    // Raw stop ID -> the rule for it. A concurrent map: its order is that of the report on removed stations
    private final Map<String, NotRailRules.Rule> notRailStops = new ConcurrentHashMap<>();

    private final TripStopTimes inHand = new TripStopTimes();

    private int tripCount;
    private int legsAdded;
    private int skippedNoStation;
    private int droppedTooFast;

    private FeedTripBuilder(FeedTables tables, RailStopTimes rows, NotRailRules notRailRules,
                            boolean keepsVehicleRuns) {
        this.tables = tables;
        this.rows = rows;
        this.stops = new TripStopTimes.Stop[rows.stopCount()];
        this.notRailRules = notRailRules;
        this.keepsVehicleRuns = keepsVehicleRuns;
        this.cutStops = notRailRules.cutStops(tables.source());
        this.cutEdgeStops = notRailRules.cutEdgeStops(tables.source());
        this.movesTimes = !tables.clock().zone().equals(GtfsTime.REFERENCE_ZONE);
    }

    /** Makes the trips of the rows' rail trips that the tables have, and finds the stops of the dropped ones. */
    static Result build(FeedTables tables, RailStopTimes rows, NotRailRules notRailRules, boolean keepsVehicleRuns,
                        List<SeatTransfers.Pair> seatTransfers) {
        FeedTripBuilder builder = new FeedTripBuilder(tables, rows, notRailRules, keepsVehicleRuns);
        rows.forEachTrip(tables.trips()::containsKey, builder::addTrip, (tripId, stopId) ->
                builder.notRailStops.putIfAbsent(stopId, tables.notRailTrips().get(tripId)));
        builder.logSummary();
        return new Result(FeedTrips.of(builder.columns, builder.stations, seatTransfers), builder.removedStations());
    }

    /** Adds a trip by its raw ID and the first run of its rows. */
    private void addTrip(String rawTripId, int firstRun) {
        tripCount++;
        inHand.take(rows, firstRun, this::stopOf);
        if (isCoach()) return;
        inHand.sortBySequence();
        inHand.fillUntimedStops();
        inHand.takeDayOffLateArrivals();
        inHand.takeDayOffLateStops();
        if (inHand.hasPlaceholderTimes()) {
            droppedTooFast++;
            log.debug("  Dropped trip {}: placeholder times, hops faster than any train", rawTripId);
            return;
        }
        List<int[]> parts = partsOnRails();
        String tripId = StopIds.of(tables.source(), rawTripId);
        RailTrip trip = tables.trips().get(rawTripId);
        List<Integer> headwayDepartures = tables.frequencies().departuresOf(rawTripId);
        for (int i = 0; i < parts.size(); i++) {
            int[] part = parts.get(i);
            String partId = parts.size() == 1 ? tripId : tripId + CUT_SEPARATOR + (i + 1);
            if (headwayDepartures.isEmpty()) {
                addRun(trip, partId, part[0], part[1], 0, parts.size() == 1);
                continue;
            }
            for (int departureSeconds : headwayDepartures) {
                addRun(trip, partId + HEADWAY_SEPARATOR + departureSeconds, part[0], part[1],
                        departureSeconds - inHand.departures[0], false);
            }
        }
    }

    private boolean isCoach() {
        for (int i = 0; i < inHand.count; i++) {
            NotRailRules.Rule rule = inHand.stop[i].coachRule();
            if (rule == null) continue;
            coachTrips.merge(rule, 1, Integer::sum);
            for (int k = 0; k < inHand.count; k++) notRailStops.putIfAbsent(inHand.stop[k].rawId(), rule);
            return true;
        }
        return false;
    }

    private TripStopTimes.Stop stopOf(int number) {
        if (stops[number] == null) stops[number] = stopOf(rows.stopId(number));
        return stops[number];
    }

    private TripStopTimes.Stop stopOf(String rawId) {
        String stationId = tables.rawToCanonicalStop().get(rawId);
        Station station = stationId == null ? null : tables.stations().get(stationId);
        int number = station == null ? StationEdges.UNKNOWN : stationNumbers.computeIfAbsent(stationId, id -> {
            stations.add(station);
            return stations.size() - 1;
        });
        return new TripStopTimes.Stop(rawId, station, number, tables.hiddenRawStops().contains(rawId),
                tables.clockErrorSeconds().getOrDefault(rawId, 0), tables.coachStops().get(rawId),
                cutStops.get(rawId), cutEdgeStops.contains(rawId));
    }

    /** The trip's stops cut at places and between stops that are not rail: each part's first stop and end. */
    private List<int[]> partsOnRails() {
        List<int[]> parts = new ArrayList<>(1);
        int first = 0;
        for (int i = 0; i < inHand.count; i++) {
            NotRailRules.Rule stopRule = inHand.stop[i].cutRule();
            if (stopRule != null) {
                notRailStops.putIfAbsent(inHand.stop[i].rawId(), stopRule);
                if (i - first >= 2) parts.add(new int[] {first, i});
                first = i + 1;
                continue;
            }
            boolean mayBeCut = i > first && inHand.stop[i - 1].endsCutEdge() && inHand.stop[i].endsCutEdge();
            NotRailRules.Rule edgeRule = !mayBeCut ? null : notRailRules
                    .cutBetween(tables.source(), inHand.stop[i - 1].rawId(), inHand.stop[i].rawId()).orElse(null);
            if (edgeRule != null) {
                notRailStops.putIfAbsent(inHand.stop[i - 1].rawId(), edgeRule);
                notRailStops.putIfAbsent(inHand.stop[i].rawId(), edgeRule);
                if (i - first >= 2) parts.add(new int[] {first, i});
                first = i;
            }
        }
        if (inHand.count - first >= 2) parts.add(new int[] {first, inHand.count});
        return parts;
    }

    /** Adds the stops from first to end as one trip, or as one for each amount its times move by on its days. */
    private void addRun(RailTrip trip, String tripId, int first, int end, int shiftSeconds, boolean isWholeTrip) {
        int stopsWithStation = 0;
        // Of the legs' times: a trip's first arrival and last departure are nowhere used
        int earliestSeconds = Integer.MAX_VALUE;
        int last = -1;
        for (int i = first; i < end; i++) {
            if (inHand.stop[i].station() == null) continue;
            if (last >= 0) {
                earliestSeconds = Math.min(earliestSeconds, Math.min(inHand.departures[last], inHand.arrivals[i]));
            }
            stopsWithStation++;
            last = i;
        }
        skippedNoStation += end - first - stopsWithStation;
        if (stopsWithStation < 2) return;
        legsAdded += stopsWithStation - 1;
        ServiceDays days = tables.services().getOrDefault(trip.serviceId(), ServiceDays.EVERY_DAY);
        String vehicleRun = isWholeTrip && keepsVehicleRuns ? trip.blockId() : null;
        List<FeedClock.Part> parts = clockPartsOf(days, earliestSeconds + shiftSeconds);
        // Split by how far its times move: each part needs an ID of its own and is of no vehicle run
        boolean isSplit = parts.size() > 1;
        for (FeedClock.Part part : parts) {
            addToColumns(trip, isSplit ? tripId + SeatTransfers.PART_SEPARATOR + part.shiftSeconds() : tripId,
                    isSplit ? null : vehicleRun, part, first, last, shiftSeconds + part.shiftSeconds());
        }
    }

    /** The amounts a run's times move by to the reference clock, each with the days it does so on. */
    private List<FeedClock.Part> clockPartsOf(ServiceDays days, int earliestSeconds) {
        if (!movesTimes) return List.of(new FeedClock.Part(0, days, ClockPhase.TOGETHER));
        return clockParts.computeIfAbsent(new ClockMove(days, earliestSeconds),
                move -> tables.clock().parts(move.days(), move.earliestSeconds()));
    }

    /** last is the trip's last stop with a station; shiftSeconds holds the part's too. */
    private void addToColumns(RailTrip trip, String tripId, String vehicleRun, FeedClock.Part part, int first,
                              int last, int shiftSeconds) {
        columns.add(tripId, trip.info(), tables.routes().get(trip.routeId()).name(), vehicleRun,
                trip.quality().bits(tables.theoretical(), part.phase()), part.days());
        boolean isFirst = true;
        for (int i = first; i <= last; i++) {
            if (inHand.stop[i].station() == null) continue;
            columns.addStop(inHand.stop[i].number(),
                    isFirst ? TripColumns.NO_LEG : inHand.arrivals[i] + shiftSeconds,
                    i == last ? TripColumns.NO_LEG : inHand.departures[i] + shiftSeconds, inHand.access[i]);
            isFirst = false;
        }
    }

    private void logSummary() {
        log.info("  Trips: {}, edges: {}", tripCount, legsAdded);
        if (droppedTooFast > 0) {
            FeedWarnings.warn(log,
                    "  {} trips dropped for placeholder times (hops faster than any train)", droppedTooFast);
        }
        if (skippedNoStation > 0) {
            FeedWarnings.warn(log, "  {} stop times without a station left out", skippedNoStation);
        }
        logCoachTrips();
    }

    /** How many trips each rule on coach stops dropped; none may mean that the feed marks its buses another way now. */
    private void logCoachTrips() {
        for (NotRailRules.Rule rule : notRailRules.coachStopRules(tables.source())) {
            Integer dropped = coachTrips.get(rule);
            if (dropped == null) {
                FeedWarnings.warn(log, "  not-rail rule {} dropped no trip", rule.text());
            } else {
                log.info("  not-rail rule {} dropped {} trips", rule.text(), dropped);
            }
        }
    }

    private List<RemovedStation> removedStations() {
        List<RemovedStation> removed = new ArrayList<>();
        notRailStops.forEach((rawStopId, rule) -> {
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
}
