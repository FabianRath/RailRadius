package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import com.railradius.util.StopIds;

import java.util.Comparator;

/**
 * Two stations that a rule may merge. {@code s1} is the one whose ID comes first, so a pair is the same, and pairs come
 * in the same order, in whatever order the network lists its stations.
 */
record StationPair(Station s1, Station s2) {

    static final Comparator<StationPair> NEAREST_FIRST = Comparator.comparingDouble(StationPair::distanceMeters)
            .thenComparing(pair -> pair.s1().getId()).thenComparing(pair -> pair.s2().getId());

    static StationPair of(Station station, Station other) {
        return station.getId().compareTo(other.getId()) <= 0 ? new StationPair(station, other)
                : new StationPair(other, station);
    }

    boolean sameSource() {
        return StopIds.source(s1.getId()).equals(StopIds.source(s2.getId()));
    }

    double distanceMeters() {
        return Coordinates.distanceMeters(s1.getLatitude(), s1.getLongitude(), s2.getLatitude(), s2.getLongitude());
    }
}
