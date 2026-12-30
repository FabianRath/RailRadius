package com.railradius.service;

import com.railradius.util.StopIds;

import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * The live trains per average day at each station and between each two stations a train links without a stop between
 * (#349). A trip counts as its running days divided by all days its feed has trains, so a daily train counts 1. Days
 * after the feed's last one are left out of both: a train two feeds share runs on the days of both
 * ({@link MergedTrips}), which would stretch the shorter feed's period and shrink all its counts. Trips of expired
 * feeds don't count: the feed of a neighbouring country often has the same trains.
 *
 * @param atStation by station index; a train that stops at a station twice counts once
 * @param between both directions together
 */
record DailyTrains(double[] atStation, Map<IndexPair, Double> between) {

    private static final int NO_TRIP = -1;

    /** Two station indexes, the smaller one first. */
    record IndexPair(int first, int second) implements Comparable<IndexPair> {

        private static final Comparator<IndexPair> ORDER =
                Comparator.comparingInt(IndexPair::first).thenComparingInt(IndexPair::second);

        static IndexPair of(int station, int other) {
            return new IndexPair(Math.min(station, other), Math.max(station, other));
        }

        @Override
        public int compareTo(IndexPair other) {
            return ORDER.compare(this, other);
        }
    }

    /** Counts the days from today on: of those before it, a store only holds the night trains' ({@link PastDays}). */
    static DailyTrains of(TimetableStore store, List<FeedTimespan> feeds, int todayEpochDay) {
        Map<String, Integer> endBySource = new HashMap<>();
        feeds.forEach(feed -> endBySource.put(feed.source(), (int) feed.validity().lastDay().toEpochDay() + 1));
        Map<String, Integer> feedDayCounts = feedDayCounts(store, endBySource, todayEpochDay);
        double[] atStation = new double[store.stations().size()];
        int[] lastTripAt = new int[atStation.length];
        Arrays.fill(lastTripAt, NO_TRIP);
        Map<IndexPair, Double> between = new HashMap<>();
        for (int trip = 0; trip < store.tripCount(); trip++) {
            if (!store.ridesIn(NetworkMode.LIVE, trip)) continue;
            double perDay = perDay(days(store, trip, endBySource, todayEpochDay), feedDayCounts,
                    StopIds.source(store.tripId(trip)));
            for (int event = store.firstEvent(trip); event < store.endEvent(trip); event++) {
                int station = store.station(event);
                if (startsCopy(store, trip, event)) break;
                if (lastTripAt[station] != trip) atStation[station] += perDay;
                lastTripAt[station] = trip;
                if (!store.hasLeg(event) || store.station(event + 1) == station) continue;
                between.merge(IndexPair.of(station, store.station(event + 1)), perDay, Double::sum);
            }
        }
        return new DailyTrains(atStation, between);
    }

    /**
     * Whether the trip goes on from here with a copy of another's stops: a lap of a ring with the next one's
     * ({@link RingLaps}), or a train at a listed place ({@link ThroughTrains}). Nobody boards in a copy.
     */
    private static boolean startsCopy(TimetableStore store, int trip, int event) {
        int first = store.firstEvent(trip);
        if (event == first || store.access().mayBoard(event)) return false;
        // A lap's copy begins where the lap did
        if (store.station(event) == store.station(first)) return true;
        if (!store.tripId(trip).contains(ThroughTrains.COPY_SEPARATOR)) return false;
        // The last stop may read as one to board at, which matters to nobody
        return IntStream.range(event, store.endEvent(trip) - 1).noneMatch(store.access()::mayBoard);
    }

    /** Per source the number of days on which any of its live trips runs, without those that run every day. */
    private static Map<String, Integer> feedDayCounts(TimetableStore store, Map<String, Integer> endBySource,
                                                      int todayEpochDay) {
        Map<String, ServiceDays> feedDays = new HashMap<>();
        for (int trip = 0; trip < store.tripCount(); trip++) {
            ServiceDays days = days(store, trip, endBySource, todayEpochDay);
            if (days == ServiceDays.EVERY_DAY || !store.ridesIn(NetworkMode.LIVE, trip)) continue;
            feedDays.merge(StopIds.source(store.tripId(trip)), days, ServiceDays::union);
        }
        Map<String, Integer> counts = new HashMap<>();
        feedDays.forEach((source, days) -> counts.put(source, days.dayCount()));
        return counts;
    }

    private static double perDay(ServiceDays days, Map<String, Integer> feedDayCounts, String source) {
        if (days == ServiceDays.EVERY_DAY) return 1;
        if (days.isEmpty()) return 0;
        return (double) days.dayCount() / feedDayCounts.get(source);
    }

    /** The trip's days from today on up to its feed's last one; endBySource has the epoch day after that. */
    private static ServiceDays days(TimetableStore store, int trip, Map<String, Integer> endBySource,
                                    int todayEpochDay) {
        ServiceDays days = store.dayPatterns().days(store.dayPattern(trip)).from(todayEpochDay);
        Integer end = endBySource.get(StopIds.source(store.tripId(trip)));
        return end == null ? days : days.before(end);
    }
}
