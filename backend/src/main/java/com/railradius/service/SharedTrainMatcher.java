package com.railradius.service;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.function.IntUnaryOperator;

/**
 * Tells whether two stops of different feeds are the same station because the same trains serve them: a cross-border
 * train is in both countries' feeds, leaving at the same minute to the same next station (or arriving at the same
 * minute from the same previous one). Works whatever the stops are called and however far apart the feeds put them.
 */
final class SharedTrainMatcher {

    // One shared minute could be chance; several trains with the same minute and neighbour are not
    static final int MIN_SHARED_TRAINS = 3;

    private final StationCalls calls;
    // By station, for those asked for
    private final Map<Integer, StationCalls.Trains> trains = new HashMap<>();

    SharedTrainMatcher(StationCalls calls) {
        this.calls = calls;
    }

    /** Neighbours are compared as the stations they are merged into by now, so those merged by name count as one. */
    boolean shareTrains(int station1, int station2, IntUnaryOperator mergedInto) {
        StationCalls.Trains trains2 = trains.computeIfAbsent(station2, calls::trains);
        if (trains2.trips().length == 0) return false;
        long[] signatures2 = new long[trains2.trips().length];
        Arrays.setAll(signatures2, i -> trains2.signature(i, mergedInto));
        Arrays.sort(signatures2);
        StationCalls.Trains trains1 = trains.computeIfAbsent(station1, calls::trains);
        int shared = 0;
        int lastShared = -1;
        // A trip's calls follow each other
        for (int i = 0; i < trains1.trips().length && shared < MIN_SHARED_TRAINS; i++) {
            if (trains1.trips()[i] == lastShared) continue;
            if (Arrays.binarySearch(signatures2, trains1.signature(i, mergedInto)) < 0) continue;
            lastShared = trains1.trips()[i];
            shared++;
        }
        return shared >= MIN_SHARED_TRAINS;
    }
}
