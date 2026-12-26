package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.StopIds;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.stream.IntStream;

/**
 * The network's trips in the order the store numbers them: by region, then by trip ID. A network whose regions are not
 * assigned yet counts as one region. A trip is named by its place in this order.
 */
final class FeedTripOrder {

    private static final String NO_REGION = "";

    // By trip ID: each feed's are already in that order, and those of two feeds differ in what they begin with
    private final List<TripColumns> feeds;
    private final Map<String, List<Integer>> feedsBySource = new HashMap<>();
    private final int[] minRunningDays;
    private final short[] feed;
    private final int[] index;
    // By feed and index
    private final int[][] place;

    FeedTripOrder(RailNetwork network) {
        feeds = new ArrayList<>(network.trips());
        feeds.sort(Comparator.comparing(trips -> trips.id(0)));
        minRunningDays = feeds.stream().mapToInt(trips -> network.minRunningDays(trips.source())).toArray();
        for (int i = 0; i < feeds.size(); i++) {
            feedsBySource.computeIfAbsent(feeds.get(i).source(), k -> new ArrayList<>()).add(i);
        }
        List<String> regions = IntStream.range(0, network.numberedStationCount())
                .mapToObj(station -> regionOf(network.station(station))).distinct().sorted().toList();
        int[] regionByStation = IntStream.range(0, network.numberedStationCount())
                .map(station -> Collections.binarySearch(regions, regionOf(network.station(station)))).toArray();
        // By region where its first trip is, then where its next one goes
        int[] nextPlace = new int[regions.size() + 1];
        for (TripColumns trips : feeds) {
            for (int trip = 0; trip < trips.tripCount(); trip++) {
                nextPlace[regionByStation[trips.station(trips.firstStop(trip))] + 1]++;
            }
        }
        Arrays.parallelPrefix(nextPlace, Integer::sum);
        feed = new short[nextPlace[regions.size()]];
        index = new int[feed.length];
        place = new int[feeds.size()][];
        for (int i = 0; i < feeds.size(); i++) {
            TripColumns trips = feeds.get(i);
            place[i] = new int[trips.tripCount()];
            for (int trip = 0; trip < trips.tripCount(); trip++) {
                int at = nextPlace[regionByStation[trips.station(trips.firstStop(trip))]]++;
                feed[at] = (short) i;
                index[at] = trip;
                place[i][trip] = at;
            }
        }
    }

    private static String regionOf(Station station) {
        return station.getRegion() == null ? NO_REGION : station.getRegion();
    }

    int size() {
        return index.length;
    }

    TripColumns columns(int place) {
        return feeds.get(feed[place]);
    }

    int index(int place) {
        return index[place];
    }

    int minRunningDays(int place) {
        return minRunningDays[feed[place]];
    }

    ServiceDays days(int place) {
        return columns(place).days(index[place]);
    }

    /** The place of the trip with this ID; empty if there is none. */
    OptionalInt placeOf(String tripId) {
        for (int i : feedsBySource.getOrDefault(StopIds.source(tripId), List.of())) {
            int trip = feeds.get(i).indexOf(tripId);
            if (trip >= 0) return OptionalInt.of(place[i][trip]);
        }
        return OptionalInt.empty();
    }
}
