package com.railradius.service;

import com.railradius.service.MergedTrips.Trip;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A trip that may be one of several feeds' copies of a train ({@link TrainCopies}), with what comparing them needs.
 *
 * @param sources       the feeds it comes from, several for a joined train
 * @param stopsAtHome   at how many stops those are at home ({@link FeedClaims})
 * @param stopByStation the number of its stop at each of its stations, which are all different
 */
record TrainCopy(Trip trip, Set<String> sources, int stopsAtHome, Map<Integer, Integer> stopByStation) {

    private static final int NO_LEG = TimetableStore.NO_LEG;
    /** The greater copy knows the train better. */
    static final Comparator<TrainCopy> BY_CLAIM = Comparator.comparingInt(TrainCopy::stopsAtHome)
            .thenComparing(copy -> copy.trip().stopCount()).thenComparing(copy -> copy.trip().tripId());

    /** Empty for a trip that stops somewhere twice or has a gap. */
    static Optional<TrainCopy> of(Trip trip, FeedClaims claims) {
        Map<Integer, Integer> stopByStation = new HashMap<>();
        for (int stop = 0; stop < trip.stopCount(); stop++) {
            boolean hasGap = stop > 0 && trip.arrivalSeconds(stop) == NO_LEG
                    || stop < trip.stopCount() - 1 && trip.departureSeconds(stop) == NO_LEG;
            if (hasGap || stopByStation.put(trip.station(stop), stop) != null) return Optional.empty();
        }
        Set<String> sources = FeedClaims.sources(trip.tripId());
        return Optional.of(new TrainCopy(trip, sources, claims.stopsAtHome(trip, sources), stopByStation));
    }

    int arrival(int stop) {
        return trip.arrivalSeconds(stop);
    }

    int departure(int stop) {
        return trip.departureSeconds(stop);
    }

    boolean hasLegFrom(int stop) {
        return stop < trip.stopCount() - 1;
    }

    /** Empty if that leaves it no day. */
    Optional<TrainCopy> without(ServiceDays days) {
        ServiceDays left = trip.days().minus(days);
        if (left.isEmpty()) return Optional.empty();
        return Optional.of(new TrainCopy(trip.withDays(left, trip.ownDays().intersect(left, 0)), sources, stopsAtHome,
                stopByStation));
    }

    /** From one station to another in seconds, NO_LEG if it doesn't go there. */
    int ride(int from, int to) {
        Integer start = stopByStation.get(from);
        Integer end = stopByStation.get(to);
        return start == null || end == null || end <= start ? NO_LEG : arrival(end) - departure(start);
    }
}
