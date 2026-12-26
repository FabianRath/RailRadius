package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.util.Arrays;
import java.util.List;
import java.util.function.IntUnaryOperator;
import java.util.stream.IntStream;

/**
 * Which trips call at each station, for the station merge: the network's trips by the station of each stop. Built
 * before any station is merged, and dropped with the merge rules. Trips are numbered through all feeds.
 */
final class StationCalls {

    // A signature's minute is shifted by one bit, which says whether it is an arrival
    private static final int ARRIVAL_BIT = 1;
    private static final int MINUTE_SHIFT = 1;

    private final List<TripColumns> feeds;
    private final int[] feedFirstTrip;
    private final int[] feedFirstStop;
    // Stops by station: those of station s are stops[firstCall[s]] up to stops[firstCall[s + 1]], in trip order
    private final int[] firstCall;
    private final int[] stops;
    private final int[] neighborCount;

    StationCalls(RailNetwork network) {
        feeds = network.trips();
        feedFirstTrip = new int[feeds.size() + 1];
        feedFirstStop = new int[feeds.size() + 1];
        firstCall = new int[network.numberedStationCount() + 1];
        for (int feed = 0; feed < feeds.size(); feed++) {
            TripColumns trips = feeds.get(feed);
            feedFirstTrip[feed + 1] = feedFirstTrip[feed] + trips.tripCount();
            feedFirstStop[feed + 1] = feedFirstStop[feed] + trips.stopCount();
            for (int stop = 0; stop < trips.stopCount(); stop++) firstCall[trips.station(stop) + 1]++;
        }
        Arrays.parallelPrefix(firstCall, Integer::sum);
        stops = new int[feedFirstStop[feeds.size()]];
        int[] next = firstCall.clone();
        for (int feed = 0; feed < feeds.size(); feed++) {
            TripColumns trips = feeds.get(feed);
            for (int stop = 0; stop < trips.stopCount(); stop++) {
                stops[next[trips.station(stop)]++] = feedFirstStop[feed] + stop;
            }
        }
        neighborCount = new int[network.numberedStationCount()];
        StationEdges neighbors = network.neighbors();
        for (int edge = 0; edge < neighbors.size(); edge++) neighborCount[neighbors.from(edge)]++;
    }

    /** How many stations the station's trips run to without a stop between. */
    int neighborCount(int station) {
        return neighborCount[station];
    }

    /** The trips that let passengers on or off at the station, ascending; none at a place trains only pass. */
    int[] passengerTrips(int station) {
        return IntStream.range(firstCall[station], firstCall[station + 1]).filter(this::isForPassengers)
                .map(this::tripOf).distinct().toArray();
    }

    boolean isPassengerStop(int station) {
        return IntStream.range(firstCall[station], firstCall[station + 1]).anyMatch(this::isForPassengers);
    }

    private boolean isForPassengers(int call) {
        int feed = feedOf(call);
        return feeds.get(feed).access(stops[call] - feedFirstStop[feed]) != StopAccess.CLOSED;
    }

    private int tripOf(int call) {
        int feed = feedOf(call);
        return feedFirstTrip[feed] + feeds.get(feed).tripOf(stops[call] - feedFirstStop[feed]);
    }

    private int feedOf(int call) {
        int found = Arrays.binarySearch(feedFirstStop, stops[call]);
        return found >= 0 ? found : -found - 2;
    }

    /**
     * The trains at a station: per call the trip, and up to two signatures of "leaves at this minute to that
     * station" and "arrives at this minute from that station". The neighbours are the ones before any merge.
     */
    record Trains(int[] trips, int[] minutes, int[] neighbors) {

        /** The signature with the neighbour's station as merged by now. */
        long signature(int i, IntUnaryOperator mergedInto) {
            return (long) minutes[i] << Integer.SIZE | mergedInto.applyAsInt(neighbors[i]);
        }
    }

    Trains trains(int station) {
        int calls = firstCall[station + 1] - firstCall[station];
        IntList trips = new IntList();
        IntList minutes = new IntList();
        IntList neighbors = new IntList();
        for (int call = firstCall[station]; call < firstCall[station] + calls; call++) {
            int feed = feedOf(call);
            TripColumns columns = feeds.get(feed);
            int stop = stops[call] - feedFirstStop[feed];
            int trip = columns.tripOf(stop);
            if (stop + 1 < columns.endStop(trip) && columns.station(stop + 1) != station) {
                trips.add(feedFirstTrip[feed] + trip);
                minutes.add(GtfsTime.minuteOfDay(columns.departureSeconds(stop)) << MINUTE_SHIFT);
                neighbors.add(columns.station(stop + 1));
            }
            if (stop > columns.firstStop(trip)) {
                trips.add(feedFirstTrip[feed] + trip);
                minutes.add(GtfsTime.minuteOfDay(columns.arrivalSeconds(stop)) << MINUTE_SHIFT | ARRIVAL_BIT);
                neighbors.add(columns.station(stop - 1));
            }
        }
        return new Trains(trips.toArray(), minutes.toArray(), neighbors.toArray());
    }
}
