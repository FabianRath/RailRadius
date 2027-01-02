package com.railradius.service;

import com.railradius.util.StopIds;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BinaryOperator;
import java.util.stream.IntStream;

/**
 * The network's trips as the search sees them, the input of {@link TimetableStore}. Stations are numbered in
 * {@link ContentOrder}, by region ({@link NetworkRegions}) first; trips by the region of their stations, then in trip ID
 * order, until {@link PastDays} brings them into that order too. So each region's trips, events and stations are
 * contiguous, as no trip crosses two regions (#257).
 * <p>
 * Trips with the same stations and times become one trip that runs on all their days. Feeds publish one train as
 * several trips that differ only in their days, and some trains are in two feeds; on the full data that was almost
 * half of all trips, each searched separately. Under the whole-journey day check (B33) this is exact: a date has the
 * train if any of the trips runs then. The merged trip keeps the ID of the first trip, or of the first whose number
 * names a train ({@link TrainNumberFeeds}), so its connections, train number and operator stand for the train; of trips
 * of one feed, of the one with most days left, as some feeds number a train anew every few weeks; of two feeds', of the
 * one at home at more of the stations ({@link FeedClaims}). The other trips' IDs
 * are dropped: nothing reads them. Trains of two numbers are merged only after the parts of cut trains
 * are joined ({@link ThroughTrains}). A theoretical trip (#280) is never merged with one of the live network, whose
 * days the live mode must keep apart, nor are trips of two {@link ClockPhase}s, which are trains an hour apart.
 *
 * @param stationIndexes by the network's number of a station, the one it has here
 * @param stationIds     the stations' IDs by their number here
 */
@Slf4j
record MergedTrips(List<Trip> trips, int[] stationIndexes, List<String> stationIds) {

    /**
     * One merged trip: the stops, times and names of one of the trips it stands for, by its columns and its index
     * there. ownDays are that trip's days. quality is the most exact of its trips' (#259): the same train in an
     * estimated source and a dated feed is the dated one. minRunningDays: the fewest its trips' feeds ask of a train
     * ({@link RareTrainFilter}). A stop is counted from 0, and its station is a number of the {@link RailNetwork}.
     */
    record Trip(TripColumns columns, int index, ServiceDays days, ServiceDays ownDays, DataQuality quality,
                int minRunningDays) {

        /** A trip that stands for itself only. */
        Trip(TripColumns columns, int index, int minRunningDays) {
            this(columns, index, columns.days(index), columns.days(index),
                    DataQuality.ofBits(columns.qualityBits(index)), minRunningDays);
        }

        private Trip withMember(Trip same) {
            return new Trip(columns, index, days.union(same.days()), ownDays,
                    DataQuality.moreExact(quality, same.quality()), Math.min(minRunningDays, same.minRunningDays()));
        }

        /** Merges two trips alike under the one the class comment says stands for both. */
        private Trip mergedWith(Trip same, int todayEpochDay, FeedClaims claims) {
            boolean sameStands = source().equals(same.source())
                    ? same.ownDaysLeft(todayEpochDay) > ownDaysLeft(todayEpochDay) : claims.isBetterKnown(same, this);
            return sameStands ? same.withMember(this) : withMember(same);
        }

        private int ownDaysLeft(int todayEpochDay) {
            return ownDays == ServiceDays.EVERY_DAY ? Integer.MAX_VALUE : ownDays.dayCountFrom(todayEpochDay);
        }

        Trip withDays(ServiceDays newDays, ServiceDays newOwnDays) {
            return new Trip(columns, index, newDays, newOwnDays, quality, minRunningDays);
        }

        /** The trip with other stops. */
        Trip withStopsOf(TripColumns newColumns, int newIndex) {
            return new Trip(newColumns, newIndex, days, ownDays, quality, minRunningDays);
        }

        String tripId() {
            return columns.id(index);
        }

        String source() {
            return StopIds.source(tripId());
        }

        TripInfo info() {
            return columns.info(index);
        }

        /** The name of its line, null if it has none; of a joined train the first part's. */
        String routeName() {
            return columns.routeName(index);
        }

        /** The vehicle's run it belongs to in its feed; null if it has none or its feed's are not kept. */
        String vehicleRun() {
            return columns.vehicleRun(index);
        }

        /** Its byte in a store: its columns' with the quality of all trips it stands for. */
        byte qualityBits() {
            return quality.in(columns.qualityBits(index));
        }

        /** Whether only the theoretical mode rides it ({@link NetworkMode}). */
        boolean isTheoretical() {
            return DataQuality.isTheoretical(columns.qualityBits(index));
        }

        int stopCount() {
            return columns.stopCount(index);
        }

        int station(int stop) {
            return columns.station(columns.firstStop(index) + stop);
        }

        int lastStation() {
            return station(stopCount() - 1);
        }

        /** {@link TimetableStore#NO_LEG} where the trip has no leg to the stop. */
        int arrivalSeconds(int stop) {
            return columns.arrivalSeconds(columns.firstStop(index) + stop);
        }

        /** {@link TimetableStore#NO_LEG} where the trip has no leg from the stop. */
        int departureSeconds(int stop) {
            return columns.departureSeconds(columns.firstStop(index) + stop);
        }

        int lastArrivalSeconds() {
            return arrivalSeconds(stopCount() - 1);
        }

        /** Its {@link StopAccess} at the stop. */
        byte access(int stop) {
            return columns.access(columns.firstStop(index) + stop);
        }
    }

    /** What became of the trips from one place in the list to another ({@link #usable}). */
    private record UsableTrips(List<Trip> trips, List<String> leftOut, int closedStops, int uselessTrips) {}

    private record SeatedPlaces(int from, int to, boolean atPlace) {}

    private static final String NO_NUMBER = "";
    // Enough for every thread to have several, whatever the trips in them take
    private static final int USABLE_CHUNK_TRIPS = 10_000;

    static MergedTrips of(RailNetwork network, int todayEpochDay) {
        FeedTripOrder order = new FeedTripOrder(network);
        TripGroups groups = TripGroups.ofAlike(order.size(), order::columns, order::index);
        FeedClaims claims = new FeedClaims(network);
        // Place of a trip that passengers stay seated from or to -> the merged trip it is part of
        Map<Integer, Trip> mergedOfSeated = new ConcurrentHashMap<>();
        List<SeatedPlaces> seatedPairs = seatedPairs(network, order);
        BitSet seated = new BitSet();
        seatedPairs.forEach(pair -> {
            seated.set(pair.from());
            seated.set(pair.to());
        });
        List<Trip> trips = IntStream.range(0, groups.size()).parallel().boxed()
                .<Trip>mapMulti((group, merged) -> {
                    if (groups.hasOneTrip(group)) {
                        Trip trip = trip(order, groups.firstTrip(group));
                        if (seated.get(groups.firstTrip(group))) mergedOfSeated.put(groups.firstTrip(group), trip);
                        merged.accept(trip);
                    } else {
                        merge(groups.trips(group).toArray(), order, todayEpochDay, claims, seated, mergedOfSeated)
                                .forEach(merged);
                    }
                }).toList();
        List<Trip> joined = ThroughTrains.joined(trips, seatPairs(trips, seatedPairs, order, mergedOfSeated), network);
        return usable(joined, network, todayEpochDay, claims);
    }

    private static Trip trip(FeedTripOrder order, int place) {
        return new Trip(order.columns(place), order.index(place), order.minRunningDays(place));
    }

    /** Merges the trips alike at these places, those of one train number under each other. */
    private static Collection<Trip> merge(int[] places, FeedTripOrder order, int todayEpochDay,
                                          FeedClaims claims, BitSet seated, Map<Integer, Trip> mergedOfSeated) {
        Map<String, Trip> byNumber = new LinkedHashMap<>();
        Map<Integer, String> numberOfSeated = new HashMap<>();
        for (int place : places) {
            String number = addByNumber(trip(order, place), byNumber, todayEpochDay, claims);
            if (seated.get(place)) numberOfSeated.put(place, number);
        }
        numberOfSeated.forEach((place, number) ->
                mergedOfSeated.put(place, byNumber.getOrDefault(number, byNumber.values().iterator().next())));
        return byNumber.values();
    }

    /** The network's seat transfers of which both trips are there, by their places in the order. */
    private static List<SeatedPlaces> seatedPairs(RailNetwork network, FeedTripOrder order) {
        List<SeatedPlaces> pairs = new ArrayList<>();
        for (SeatTransfers.Pair pair : network.seatTransfers()) {
            OptionalInt from = order.placeOf(pair.fromTripId());
            OptionalInt to = order.placeOf(pair.toTripId());
            if (from.isPresent() && to.isPresent()) {
                pairs.add(new SeatedPlaces(from.getAsInt(), to.getAsInt(), pair.atPlace()));
            }
        }
        return pairs;
    }

    /** Those seat transfers between the merged trips, by their places in the list. */
    private static List<ThroughTrainLinks.SeatPair> seatPairs(List<Trip> trips, List<SeatedPlaces> seatedPairs,
                                                              FeedTripOrder order,
                                                              Map<Integer, Trip> mergedOfSeated) {
        Map<Trip, Integer> placeInList = new IdentityHashMap<>();
        mergedOfSeated.values().forEach(trip -> placeInList.put(trip, null));
        if (placeInList.isEmpty()) return List.of();
        for (int i = 0; i < trips.size(); i++) {
            if (placeInList.containsKey(trips.get(i))) placeInList.put(trips.get(i), i);
        }
        List<ThroughTrainLinks.SeatPair> pairs = new ArrayList<>();
        for (SeatedPlaces pair : seatedPairs) {
            pairs.add(new ThroughTrainLinks.SeatPair(placeInList.get(mergedOfSeated.get(pair.from())),
                    order.days(pair.from()), placeInList.get(mergedOfSeated.get(pair.to())), order.days(pair.to()),
                    pair.atPlace()));
        }
        return pairs;
    }

    /**
     * Merges a trip with those of its stations and times that have its train number, and answers under which number.
     * Two trains coupled up to a junction stay two until the parts of cut trains are joined, as each runs on to its
     * own end. A trip whose number names no train goes with the first train there is.
     */
    private static String addByNumber(Trip trip, Map<String, Trip> byNumber, int todayEpochDay,
                                      FeedClaims claims) {
        BinaryOperator<Trip> standingForBoth = (known, same) -> known.mergedWith(same, todayEpochDay, claims);
        String number = ThroughTrainLinks.joiningNumber(trip);
        if (number == null) {
            // No number of its own: it goes with the first train there is, or waits for one
            String first = byNumber.isEmpty() ? NO_NUMBER : byNumber.keySet().iterator().next();
            byNumber.merge(first, trip, first.equals(NO_NUMBER) ? standingForBoth : Trip::withMember);
            return first;
        }
        // The trip with the number stands for the train: its parts are found by it
        Trip numberless = byNumber.remove(NO_NUMBER);
        byNumber.merge(number, numberless == null ? trip : trip.withMember(numberless), standingForBoth);
        return number;
    }

    /**
     * The trips as passengers can ride them ({@link PassengerStops}), merged once more: a train one feed cuts can be
     * whole in another, and trips can differ only in places closed to passengers. Before that, two feeds' copies of a
     * train that differ are made one ({@link TrainCopies}). Of two alike, one that is the same
     * train from end to end stands for both: feeds keep passengers of two coupled trains seated in the one going on.
     */
    private static MergedTrips usable(List<Trip> trips, RailNetwork network, int todayEpochDay,
                                      FeedClaims claims) {
        List<UsableTrips> parts = IntStream.range(0, Math.ceilDiv(trips.size(), USABLE_CHUNK_TRIPS)).parallel()
                .mapToObj(chunk -> usablePart(trips.subList(chunk * USABLE_CHUNK_TRIPS,
                        Math.min((chunk + 1) * USABLE_CHUNK_TRIPS, trips.size())), network)).toList();
        int closedStops = parts.stream().mapToInt(UsableTrips::closedStops).sum();
        if (closedStops > 0) {
            log.info("Passenger stops: {} stop times where nobody can get on or off, or repeated, left out; "
                    + "{} trips gone", closedStops, parts.stream().mapToInt(UsableTrips::uselessTrips).sum());
        }
        List<String> leftOut = parts.stream().flatMap(part -> part.leftOut().stream()).toList();
        if (!leftOut.isEmpty()) {
            log.warn("{} trips left out, as the search can't take them, such as {}", leftOut.size(),
                    leftOut.getFirst());
        }
        network.setLeftOutTrips(leftOut);
        List<Trip> usable = TrainCopies.merged(parts.stream().flatMap(part -> part.trips().stream()).toList(), claims);
        TripGroups groups = TripGroups.ofAlike(usable.size(), i -> usable.get(i).columns(),
                i -> usable.get(i).index());
        List<Trip> merged = IntStream.range(0, groups.size()).parallel().mapToObj(group -> groups.trips(group)
                .mapToObj(usable::get).reduce((first, same) -> mergedUsable(first, same, todayEpochDay, claims))
                .orElseThrow()).toList();
        return numbered(RingLaps.continued(merged, network), network);
    }

    private static UsableTrips usablePart(List<Trip> trips, RailNetwork network) {
        PassengerStops passengerStops = new PassengerStops();
        List<Trip> kept = new ArrayList<>(trips.size());
        List<String> leftOut = new ArrayList<>();
        int closedStops = 0;
        int uselessTrips = 0;
        for (Trip trip : trips) {
            Optional<Trip> usable = passengerStops.of(trip);
            closedStops += trip.stopCount() - usable.map(Trip::stopCount).orElse(0);
            if (usable.isEmpty()) {
                uselessTrips++;
                continue;
            }
            Optional<String> problem = TripLimits.problemOf(usable.get());
            if (problem.isPresent()) {
                leftOut.add(described(usable.get(), network) + ": " + problem.get());
            } else {
                kept.add(usable.get());
            }
        }
        return new UsableTrips(kept, leftOut, closedStops, uselessTrips);
    }

    private static Trip mergedUsable(Trip first, Trip same, int todayEpochDay, FeedClaims claims) {
        boolean firstIsOne = first.columns().isOneTrain(first.index());
        if (firstIsOne == same.columns().isOneTrain(same.index())) return first.mergedWith(same, todayEpochDay, claims);
        return firstIsOne ? first.withMember(same) : same.withMember(first);
    }

    private static String described(Trip trip, RailNetwork network) {
        return trip.tripId() + " from " + network.station(trip.station(0)).getName() + " to "
                + network.station(trip.lastStation()).getName();
    }

    /** The trips with the stations they still stop at numbered ({@link ContentOrder}). */
    private static MergedTrips numbered(List<Trip> trips, RailNetwork network) {
        BitSet served = new BitSet(network.numberedStationCount());
        for (Trip trip : trips) {
            for (int stop = 0; stop < trip.stopCount(); stop++) served.set(trip.station(stop));
        }
        int[] stationIndexes = new int[network.numberedStationCount()];
        List<String> stationIds = new ArrayList<>(served.cardinality());
        for (int station : ContentOrder.stations(served.stream().toArray(), network::station)) {
            stationIndexes[station] = stationIds.size();
            stationIds.add(network.station(station).getId());
        }
        return new MergedTrips(trips, stationIndexes, stationIds);
    }
}
