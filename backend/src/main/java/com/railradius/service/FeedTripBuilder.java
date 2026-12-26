package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.service.GtfsTripLoader.FeedTables;
import com.railradius.service.GtfsTripLoader.GtfsStopTime;
import com.railradius.service.RailTripReader.RailTrip;
import com.railradius.util.Coordinates;
import com.railradius.util.GtfsTime;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Makes a feed's {@link FeedTrips} of its stop times, trip by trip: drops coaches and trips with placeholder times,
 * fills blank times, cuts trips where they leave the railway, runs them at their headways and moves their times onto
 * the reference clock.
 */
@Slf4j
final class FeedTripBuilder {

    /** Between a trip's ID and the seconds its times moved, where a clock change splits it. */
    static final String PART_SEPARATOR = "@";
    private static final String CUT_SEPARATOR = "~";
    private static final String HEADWAY_SEPARATOR = "~h";
    private static final int MAX_TOO_FAST_HOPS = 2;
    // Two stops this near are less than 19 km apart, too short a hop to be too fast (StationSanity)
    private static final double SHORT_HOP_DEG = 0.12;

    /** A raw stop as the feed's trips need it; station is null for one without a place. */
    private record Stop(String rawId, Station station, int number, NotRailRules.Rule cutRule) {}

    private record ClockMove(ServiceDays days, int earliestSeconds) {}

    private final FeedTables tables;
    private final NotRailRules notRailRules;
    private final boolean keepsVehicleRuns;
    private final Map<String, NotRailRules.Rule> cutStops;
    private final boolean movesTimes;
    private final Map<String, Stop> stops = new HashMap<>();
    private final Map<String, Integer> stationNumbers = new HashMap<>();
    private final List<Station> stations = new ArrayList<>();
    private final Map<ClockMove, List<FeedClock.Part>> clockParts = new HashMap<>();
    private final TripColumns columns = new TripColumns();
    private final Map<NotRailRules.Rule, Integer> coachTrips = new HashMap<>();

    // The trip in hand: its first `count` stops
    private int count;
    private Stop[] stop = new Stop[0];
    private int[] arrivals;
    private int[] departures;
    private byte[] access;

    private int legsAdded;
    private int skippedNoStation;
    private int droppedTooFast;

    FeedTripBuilder(FeedTables tables, NotRailRules notRailRules, boolean keepsVehicleRuns) {
        this.tables = tables;
        this.notRailRules = notRailRules;
        this.keepsVehicleRuns = keepsVehicleRuns;
        this.cutStops = notRailRules.cutStops(tables.source());
        this.movesTimes = !tables.clock().zone().equals(FeedClock.REFERENCE_ZONE);
    }

    /** Adds a batch of trips by their raw IDs, in the order of the map; returns how many legs they have. */
    int add(Map<String, List<GtfsStopTime>> stopTimesByTrip) {
        int legsBefore = legsAdded;
        skippedNoStation = 0;
        droppedTooFast = 0;
        stopTimesByTrip.forEach(this::addTrip);
        if (droppedTooFast > 0) {
            log.warn("  Batch: {} trips dropped for placeholder times (hops faster than any train)", droppedTooFast);
        }
        if (skippedNoStation > 0) {
            log.warn("  Batch: {} edges added, {} stop times without a station left out", legsAdded - legsBefore,
                    skippedNoStation);
        }
        return legsAdded - legsBefore;
    }

    /** How many trips each rule on coach stops dropped, by the rule. */
    Map<NotRailRules.Rule, Integer> coachTrips() {
        return coachTrips;
    }

    private void addTrip(String rawTripId, List<GtfsStopTime> stopTimes) {
        if (!tables.hiddenRawStops().isEmpty()) {
            stopTimes.removeIf(stopTime -> tables.hiddenRawStops().contains(stopTime.stopId()));
        }
        if (isCoach(stopTimes)) return;
        stopTimes.sort(Comparator.comparingInt(GtfsStopTime::sequence));
        take(stopTimes);
        fillUntimedStops();
        takeDayOffLateArrivals();
        if (hasPlaceholderTimes()) {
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
                        departureSeconds - departures[0], false);
            }
        }
    }

    private boolean isCoach(List<GtfsStopTime> stopTimes) {
        if (tables.coachStops().isEmpty()) return false;
        for (GtfsStopTime stopTime : stopTimes) {
            NotRailRules.Rule rule = tables.coachStops().get(stopTime.stopId());
            if (rule == null) continue;
            coachTrips.merge(rule, 1, Integer::sum);
            stopTimes.forEach(st -> tables.notRailStops().putIfAbsent(st.stopId(), rule));
            return true;
        }
        return false;
    }

    private void take(List<GtfsStopTime> stopTimes) {
        count = stopTimes.size();
        if (stop.length < count) {
            stop = new Stop[2 * count];
            arrivals = new int[2 * count];
            departures = new int[2 * count];
            access = new byte[2 * count];
        }
        for (int i = 0; i < count; i++) {
            GtfsStopTime stopTime = stopTimes.get(i);
            stop[i] = stops.computeIfAbsent(stopTime.stopId(), this::stopOf);
            arrivals[i] = stopTime.arrivalSeconds();
            departures[i] = stopTime.departureSeconds();
            access[i] = stopTime.access();
        }
    }

    private Stop stopOf(String rawId) {
        String stationId = tables.rawToCanonicalStop().get(rawId);
        Station station = stationId == null ? null : tables.stations().get(stationId);
        int number = station == null ? StationEdges.UNKNOWN : stationNumbers.computeIfAbsent(stationId, id -> {
            stations.add(station);
            return stations.size() - 1;
        });
        return new Stop(rawId, station, number, cutStops.get(rawId));
    }

    private void fillUntimedStops() {
        boolean allTimed = true;
        for (int i = 0; i < count; i++) {
            allTimed &= arrivals[i] != UntimedStops.NO_TIME && departures[i] != UntimedStops.NO_TIME;
        }
        if (allTimed) return;
        int[] filledArrivals = Arrays.copyOf(arrivals, count);
        int[] filledDepartures = Arrays.copyOf(departures, count);
        double[] gapMeters = new double[count];
        for (int i = 1; i < count; i++) {
            if (stop[i - 1].station() != null && stop[i].station() != null) {
                gapMeters[i] = meters(stop[i - 1].station(), stop[i].station());
            }
        }
        UntimedStops.fill(filledArrivals, filledDepartures, gapMeters);
        int kept = 0;
        for (int i = 0; i < count; i++) {
            if (filledArrivals[i] == UntimedStops.NO_TIME) continue;
            stop[kept] = stop[i];
            access[kept] = access[i];
            arrivals[kept] = filledArrivals[i];
            departures[kept++] = filledDepartures[i];
        }
        count = kept;
    }

    /**
     * China's feed gives the arrival of some trains that stand at a station over midnight a day too late (47:50, then
     * a departure at 24:09), which would make every journey past that stop a day longer. An arrival after its own
     * departure loses a day if it then lies between the departure of the stop before and its own.
     */
    private void takeDayOffLateArrivals() {
        for (int i = 1; i < count; i++) {
            int dayEarlier = arrivals[i] - GtfsTime.SECONDS_PER_DAY;
            if (arrivals[i] > departures[i] && dayEarlier <= departures[i] && dayEarlier >= departures[i - 1]) {
                arrivals[i] = dayEarlier;
            }
        }
    }

    private boolean hasPlaceholderTimes() {
        int tooFastHops = 0;
        for (int i = 1; i < count; i++) {
            Station from = stop[i - 1].station();
            Station to = stop[i].station();
            if (from == null || to == null || Coordinates.areNear(from.getLatitude(), from.getLongitude(),
                    to.getLatitude(), to.getLongitude(), SHORT_HOP_DEG)) {
                continue;
            }
            if (StationSanity.fasterThanAnyTrain(meters(from, to), arrivals[i] - departures[i - 1])
                    && ++tooFastHops > MAX_TOO_FAST_HOPS) {
                return true;
            }
        }
        return false;
    }

    private static double meters(Station from, Station to) {
        return Coordinates.distanceMeters(from.getLatitude(), from.getLongitude(), to.getLatitude(), to.getLongitude());
    }

    /** The trip's stops cut at places and between stops that are not rail: each part's first stop and end. */
    private List<int[]> partsOnRails() {
        List<int[]> parts = new ArrayList<>(1);
        int first = 0;
        for (int i = 0; i < count; i++) {
            NotRailRules.Rule stopRule = stop[i].cutRule();
            if (stopRule != null) {
                tables.notRailStops().putIfAbsent(stop[i].rawId(), stopRule);
                if (i - first >= 2) parts.add(new int[] {first, i});
                first = i + 1;
                continue;
            }
            NotRailRules.Rule edgeRule = i == first ? null : notRailRules
                    .cutBetween(tables.source(), stop[i - 1].rawId(), stop[i].rawId()).orElse(null);
            if (edgeRule != null) {
                tables.notRailStops().putIfAbsent(stop[i - 1].rawId(), edgeRule);
                tables.notRailStops().putIfAbsent(stop[i].rawId(), edgeRule);
                if (i - first >= 2) parts.add(new int[] {first, i});
                first = i;
            }
        }
        if (count - first >= 2) parts.add(new int[] {first, count});
        return parts;
    }

    /** Adds the stops from first to end as one trip, or as one for each amount its times move by on its days. */
    private void addRun(RailTrip trip, String tripId, int first, int end, int shiftSeconds, boolean isWholeTrip) {
        int stopsWithStation = 0;
        // Of the legs' times: a trip's first arrival and last departure are nowhere used
        int earliestSeconds = Integer.MAX_VALUE;
        int last = -1;
        for (int i = first; i < end; i++) {
            if (stop[i].station() == null) continue;
            if (last >= 0) earliestSeconds = Math.min(earliestSeconds, Math.min(departures[last], arrivals[i]));
            stopsWithStation++;
            last = i;
        }
        skippedNoStation += end - first - stopsWithStation;
        if (stopsWithStation < 2) return;
        legsAdded += stopsWithStation - 1;
        String serviceId = tables.rawToCanonicalService().get(trip.serviceId());
        ServiceDays days = serviceId == null ? ServiceDays.EVERY_DAY : tables.services().get(serviceId);
        String vehicleRun = isWholeTrip && keepsVehicleRuns ? trip.blockId() : null;
        if (!movesTimes) {
            addToColumns(trip, tripId, vehicleRun, days, first, end, shiftSeconds);
            return;
        }
        List<FeedClock.Part> parts = clockParts.computeIfAbsent(
                new ClockMove(days, earliestSeconds + shiftSeconds),
                move -> tables.clock().parts(move.days(), move.earliestSeconds()));
        for (FeedClock.Part part : parts) {
            boolean isMoved = part.shiftSeconds() != 0 || part.days() != days;
            String partId = isMoved && parts.size() > 1 ? tripId + PART_SEPARATOR + part.shiftSeconds() : tripId;
            addToColumns(trip, partId, partId.equals(tripId) ? vehicleRun : null, part.days(), first, end,
                    shiftSeconds + part.shiftSeconds());
        }
    }

    private void addToColumns(RailTrip trip, String tripId, String vehicleRun, ServiceDays days, int first, int end,
                              int shiftSeconds) {
        columns.add(tripId, trip.info(), tables.routes().get(trip.routeId()).name(), vehicleRun,
                trip.quality().bits(tables.theoretical()), days);
        int last = end - 1;
        while (stop[last].station() == null) last--;
        boolean isFirst = true;
        for (int i = first; i <= last; i++) {
            if (stop[i].station() == null) continue;
            columns.addStop(stop[i].number(), isFirst ? TimetableStore.NO_LEG : arrivals[i] + shiftSeconds,
                    i == last ? TimetableStore.NO_LEG : departures[i] + shiftSeconds, access[i]);
            isFirst = false;
        }
    }

    /** The feed's trips without those {@link WrongTimes} finds; seatTransfers name them without their parts. */
    FeedTrips finish(List<SeatTransfers.Pair> seatTransfers) {
        StationEdges edges = edges(columns, IntStream.range(0, columns.tripCount()).toArray());
        BitSet dropped = WrongTimes.trips(columns, stations, edges);
        int[] kept = IntStream.range(0, columns.tripCount()).filter(trip -> !dropped.get(trip)).toArray();
        // A trip can bring in a station that no kept trip uses, and stops without a trip have a number here too
        int[] newNumber = new int[stations.size()];
        Arrays.fill(newNumber, StationEdges.UNKNOWN);
        List<Station> used = new ArrayList<>();
        for (int trip : kept) {
            for (int stop = columns.firstStop(trip); stop < columns.endStop(trip); stop++) {
                int station = columns.station(stop);
                if (newNumber[station] != StationEdges.UNKNOWN) continue;
                newNumber[station] = used.size();
                used.add(stations.get(station));
            }
        }
        StationEdges keptEdges = new StationEdges();
        StationEdges oldEdges = dropped.isEmpty() ? edges : edges(columns, kept);
        for (int edge = 0; edge < oldEdges.size(); edge++) {
            keptEdges.add(newNumber[oldEdges.from(edge)], newNumber[oldEdges.to(edge)]);
        }
        String[] ids = new String[columns.tripCount()];
        for (int trip : kept) ids[trip] = columns.id(trip);
        return new FeedTrips(used, columns.packed(inIdOrder(kept, ids), newNumber), keptEdges, SeatTransfers.ofParts(
                seatTransfers, Arrays.stream(kept).mapToObj(trip -> ids[trip]).collect(Collectors.toSet())));
    }

    private static StationEdges edges(TripColumns columns, int[] trips) {
        StationEdges edges = new StationEdges();
        for (int trip : trips) {
            for (int stop = columns.firstStop(trip) + 1; stop < columns.endStop(trip); stop++) {
                edges.add(columns.station(stop - 1), columns.station(stop));
            }
        }
        return edges;
    }

    /** The trips by ID; of two with one ID, as where a feed gives a headway twice, the last one. */
    private static int[] inIdOrder(int[] trips, String[] ids) {
        int[] order = Arrays.stream(trips).boxed().sorted(Comparator.comparing(trip -> ids[trip]))
                .mapToInt(Integer::intValue).toArray();
        return IntStream.range(0, order.length)
                .filter(i -> i + 1 == order.length || !ids[order[i]].equals(ids[order[i + 1]]))
                .map(i -> order[i]).toArray();
    }
}
