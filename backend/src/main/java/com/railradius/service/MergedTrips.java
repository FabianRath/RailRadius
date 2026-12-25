package com.railradius.service;

import com.railradius.model.Connection;
import com.railradius.model.Station;
import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The network's trips as the search sees them, the input of {@link TimetableStore}. Trips are numbered by the region of
 * their stations ({@link NetworkRegions}), then in trip ID order; stations in order of first appearance. So each
 * region's trips, events and stations are contiguous, as no trip crosses two regions (#257).
 * <p>
 * Trips with the same stations and times become one trip that runs on all their days. Feeds publish one train as
 * several trips that differ only in their days, and some trains are in two feeds; on the full data that was almost
 * half of all trips, each searched separately. Under the whole-journey day check (B33) this is exact: a date has the
 * train if any of the trips runs then. The merged trip keeps the ID of the first trip, or of the first whose number
 * names a train ({@link TrainNumberFeeds}), so its connections, train number and operator stand for the train; of trips
 * of one feed, of the one with most days left, as some feeds number a train anew every few weeks. The other trips' IDs
 * are dropped: nothing reads them. Trains of two numbers are merged only after the parts of cut trains
 * are joined ({@link ThroughTrains}). A theoretical trip (#280) is never merged with one of the live network, whose
 * days the live mode must keep apart.
 */
@Slf4j
record MergedTrips(List<Trip> trips, Map<String, Integer> stationIndexes, int sourceTripCount) {

    /**
     * One merged trip. tripId is that of one of the trips it stands for, ownDays are that trip's. access: its stops'
     * {@link StopAccess}. legConnections[i] is leg i's connection, null where the trip has none. quality is the most
     * exact of its trips' (#259): the same train in an estimated source and a dated feed is the dated one.
     * theoretical: only the theoretical mode rides it ({@link NetworkMode}). minRunningDays: the fewest its trips'
     * feeds ask of a train ({@link RareTrainFilter}).
     */
    record Trip(String tripId, List<String> stops, int[] stationIndexes, byte[] access, Connection[] legConnections,
                ServiceDays days, ServiceDays ownDays, DataQuality quality, boolean theoretical, int minRunningDays) {

        private Trip withMember(Trip same) {
            return new Trip(tripId, stops, stationIndexes, access, legConnections, days.union(same.days()),
                    ownDays, DataQuality.moreExact(quality, same.quality()), theoretical,
                    Math.min(minRunningDays, same.minRunningDays()));
        }

        /** Merges two trips alike under the one the class comment says stands for both. */
        private Trip mergedWith(Trip same, int todayEpochDay) {
            boolean sameFeed = StopIds.source(tripId).equals(StopIds.source(same.tripId));
            return sameFeed && same.ownDaysLeft(todayEpochDay) > ownDaysLeft(todayEpochDay)
                    ? same.withMember(this) : withMember(same);
        }

        private int ownDaysLeft(int todayEpochDay) {
            return ownDays == ServiceDays.EVERY_DAY ? Integer.MAX_VALUE : ownDays.from(todayEpochDay).dayCount();
        }

        byte accessAt(int stop) {
            return access.length == 0 ? StopAccess.OPEN : access[stop];
        }

        /** {@link TimetableStore#NO_LEG} where the trip has no leg to the stop. */
        int arrivalSeconds(int stop) {
            Connection leg = stop > 0 ? legConnections[stop - 1] : null;
            return leg == null ? TimetableStore.NO_LEG : leg.getArrivalTimeSeconds();
        }

        /** {@link TimetableStore#NO_LEG} where the trip has no leg from the stop. */
        int departureSeconds(int stop) {
            Connection leg = stop < legConnections.length ? legConnections[stop] : null;
            return leg == null ? TimetableStore.NO_LEG : leg.getDepartureTimeSeconds();
        }

        int lastArrivalSeconds() {
            return arrivalSeconds(stops.size() - 1);
        }
    }

    /** The stations, their access and the leg times of a trip, and whether it is theoretical, compared by content. */
    private record TripKey(int[] stationIndexes, byte[] access, int[] legSeconds, boolean theoretical) {

        static TripKey of(Trip trip) {
            Connection[] legs = trip.legConnections();
            int[] legSeconds = new int[legs.length * 2];
            for (int leg = 0; leg < legs.length; leg++) {
                legSeconds[2 * leg] = legs[leg] != null ? legs[leg].getDepartureTimeSeconds() : TimetableStore.NO_LEG;
                legSeconds[2 * leg + 1] = legs[leg] != null ? legs[leg].getArrivalTimeSeconds() : TimetableStore.NO_LEG;
            }
            return new TripKey(trip.stationIndexes(), trip.access(), legSeconds, trip.theoretical());
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof TripKey key && Arrays.equals(stationIndexes, key.stationIndexes)
                    && Arrays.equals(legSeconds, key.legSeconds) && Arrays.equals(access, key.access)
                    && theoretical == key.theoretical;
        }

        @Override
        public int hashCode() {
            return 31 * (31 * Arrays.hashCode(stationIndexes) + Arrays.hashCode(legSeconds))
                    + Boolean.hashCode(theoretical);
        }
    }

    private static final String NO_NUMBER = "";

    static MergedTrips of(RailNetwork network, int todayEpochDay) {
        Map<String, List<Connection>> connectionsByTrip = network.connectionsByTrip();
        List<String> tripIds = inRegionOrder(network);
        Map<String, Integer> stationIndexes = new HashMap<>();
        // Insertion order keeps the trips numbered in the order of their first trip ID
        Map<TripKey, Map<String, Trip>> tripsByTimes = new LinkedHashMap<>();
        Set<String> seatedTrips = network.seatTransfers().stream()
                .flatMap(pair -> Stream.of(pair.fromTripId(), pair.toTripId())).collect(Collectors.toSet());
        Map<String, Supplier<Trip>> mergedOfSeated = new HashMap<>();
        for (String tripId : tripIds) {
            List<String> stops = network.getStopsOnTrip(tripId);
            Trip trip = new Trip(tripId, stops, indexesOf(stops, stationIndexes), network.getStopAccess(tripId),
                    legConnections(stops, connectionsByTrip.getOrDefault(tripId, List.of())),
                    network.getServiceDays(tripId), network.getServiceDays(tripId), network.getQuality(tripId),
                    network.isTheoretical(tripId), network.minRunningDays(tripId));
            Map<String, Trip> byNumber = tripsByTimes.computeIfAbsent(TripKey.of(trip), key -> new LinkedHashMap<>());
            String number = addByNumber(trip, byNumber, network, todayEpochDay);
            if (seatedTrips.contains(tripId)) {
                mergedOfSeated.put(tripId, () -> byNumber.getOrDefault(number, byNumber.values().iterator().next()));
            }
        }
        List<ThroughTrainLinks.SeatPair> seatPairs = network.seatTransfers().stream()
                .filter(pair -> mergedOfSeated.containsKey(pair.fromTripId())
                        && mergedOfSeated.containsKey(pair.toTripId()))
                .map(pair -> new ThroughTrainLinks.SeatPair(mergedOfSeated.get(pair.fromTripId()).get(),
                        network.getServiceDays(pair.fromTripId()), mergedOfSeated.get(pair.toTripId()).get(),
                        network.getServiceDays(pair.toTripId())))
                .toList();
        List<Trip> trips = tripsByTimes.values().stream().flatMap(byNumber -> byNumber.values().stream()).toList();
        return usable(ThroughTrains.joined(trips, seatPairs, network), network, tripIds.size(), todayEpochDay);
    }

    /**
     * Merges a trip with those of its stations and times that have its train number, and answers under which number.
     * Two trains coupled up to a junction stay two until the parts of cut trains are joined, as each runs on to its
     * own end. A trip whose number names no train goes with the first train there is.
     */
    private static String addByNumber(Trip trip, Map<String, Trip> byNumber, RailNetwork network,
                                      int todayEpochDay) {
        String joiningNumber = ThroughTrainLinks.joiningNumber(trip, network);
        String number = joiningNumber;
        if (number == null) number = byNumber.isEmpty() ? NO_NUMBER : byNumber.keySet().iterator().next();
        // The trip with the number stands for the train: its parts are found by it
        Trip withoutNumber = number.equals(NO_NUMBER) ? null : byNumber.remove(NO_NUMBER);
        boolean standsForNumber = joiningNumber != null || number.equals(NO_NUMBER);
        byNumber.merge(number, withoutNumber == null ? trip : trip.withMember(withoutNumber), (known, same) ->
                standsForNumber ? known.mergedWith(same, todayEpochDay) : known.withMember(same));
        return number;
    }

    /**
     * The trips as passengers can ride them ({@link PassengerStops}), merged once more: a train one feed cuts can be
     * whole in another, and trips can differ only in places closed to passengers. Of two alike, one that is the same
     * train from end to end stands for both: feeds keep passengers of two coupled trains seated in the one going on.
     */
    private static MergedTrips usable(List<Trip> trips, RailNetwork network, int sourceTripCount,
                                      int todayEpochDay) {
        Map<TripKey, Trip> tripsByTimes = new LinkedHashMap<>();
        int closedStops = 0;
        int uselessTrips = 0;
        List<String> leftOut = new ArrayList<>();
        for (Trip trip : trips) {
            Optional<Trip> usable = PassengerStops.of(trip);
            closedStops += trip.stops().size() - usable.map(kept -> kept.stops().size()).orElse(0);
            if (usable.isEmpty()) {
                uselessTrips++;
                continue;
            }
            Optional<String> problem = SearchLimits.problemOf(usable.get());
            if (problem.isPresent()) {
                leftOut.add(described(usable.get(), network) + ": " + problem.get());
                continue;
            }
            tripsByTimes.merge(TripKey.of(usable.get()), usable.get(), (first, same) -> {
                boolean firstIsOne = isOneTrain(first, network);
                if (firstIsOne == isOneTrain(same, network)) return first.mergedWith(same, todayEpochDay);
                return firstIsOne ? first.withMember(same) : same.withMember(first);
            });
        }
        if (closedStops > 0) {
            log.info("Passenger stops: {} stop times where nobody can get on or off, or repeated, left out; "
                    + "{} trips gone", closedStops, uselessTrips);
        }
        if (!leftOut.isEmpty()) {
            log.warn("{} trips left out, as the search can't take them, such as {}", leftOut.size(),
                    leftOut.getFirst());
        }
        network.setLeftOutTrips(leftOut);
        return numbered(List.copyOf(tripsByTimes.values()), sourceTripCount);
    }

    private static String described(Trip trip, RailNetwork network) {
        return trip.tripId() + " from " + network.getStation(trip.stops().getFirst()).getName() + " to "
                + network.getStation(trip.stops().getLast()).getName();
    }

    /** Whether the trip goes on under no other train's number on its way ({@link JoinedTrainInfo}). */
    private static boolean isOneTrain(Trip trip, RailNetwork network) {
        TripInfo info = network.tripInfo(trip.tripId());
        return info == null || info.earlier().isEmpty();
    }

    /** The trips with the stations they still stop at numbered in order of first appearance. */
    private static MergedTrips numbered(List<Trip> trips, int sourceTripCount) {
        Map<String, Integer> stationIndexes = new HashMap<>();
        List<Trip> numbered = trips.stream()
                .map(trip -> new Trip(trip.tripId(), trip.stops(), indexesOf(trip.stops(), stationIndexes),
                        trip.access(), trip.legConnections(), trip.days(), trip.ownDays(), trip.quality(),
                        trip.theoretical(), trip.minRunningDays()))
                .toList();
        return new MergedTrips(numbered, stationIndexes, sourceTripCount);
    }

    /** By region, then trip ID; a network whose regions are not assigned yet counts as one region. */
    private static List<String> inRegionOrder(RailNetwork network) {
        Map<String, String> regionByTrip = new HashMap<>();
        for (String tripId : network.tripIds()) {
            List<String> stops = network.getStopsOnTrip(tripId);
            Station first = stops.isEmpty() ? null : network.getStation(stops.getFirst());
            regionByTrip.put(tripId, first == null || first.getRegion() == null ? "" : first.getRegion());
        }
        return network.tripIds().stream()
                .sorted(Comparator.comparing((String tripId) -> regionByTrip.get(tripId)).thenComparing(tripId -> tripId))
                .toList();
    }

    private static int[] indexesOf(List<String> stops, Map<String, Integer> stationIndexes) {
        int[] indexes = new int[stops.size()];
        for (int i = 0; i < indexes.length; i++) {
            indexes[i] = stationIndexes.computeIfAbsent(stops.get(i), id -> stationIndexes.size());
        }
        return indexes;
    }

    // A trip can run the same edge twice (loops); like the per-edge lookup this replaces, each such leg gets the
    // trip's last connection on that edge
    private static Connection[] legConnections(List<String> stops, List<Connection> tripConnections) {
        Connection[] legs = new Connection[Math.max(stops.size() - 1, 0)];
        for (Connection c : tripConnections) {
            for (int leg = 0; leg < legs.length; leg++) {
                if (stops.get(leg).equals(c.getFromStopId()) && stops.get(leg + 1).equals(c.getToStopId())) {
                    legs[leg] = c;
                }
            }
        }
        return legs;
    }
}
