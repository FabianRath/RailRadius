package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.StopIds;

import java.util.Comparator;

/**
 * Two stations that a rule may merge. {@code s1} is the one whose ID comes first, so a pair is the same, and pairs come
 * in the same order, in whatever order the network lists its stations.
 */
record StationPair(Station s1, Station s2, double distanceMeters) {

    static final Comparator<StationPair> NEAREST_FIRST = Comparator.comparingDouble(StationPair::distanceMeters)
            .thenComparing(pair -> pair.s1().getId()).thenComparing(pair -> pair.s2().getId());

    static StationPair of(Station station, Station other) {
        boolean inOrder = station.getId().compareTo(other.getId()) <= 0;
        Station s1 = inOrder ? station : other;
        Station s2 = inOrder ? other : station;
        return new StationPair(s1, s2, s1.metersTo(s2));
    }

    boolean sameSource() {
        return StopIds.source(s1.getId()).equals(StopIds.source(s2.getId()));
    }
}
