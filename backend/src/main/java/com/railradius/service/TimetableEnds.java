package com.railradius.service;

import com.railradius.util.StopIds;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalInt;
import java.util.stream.IntStream;

/**
 * The last day, as an epoch day, on which trains run that a mode rides (#401): of a feed and from a station. A feed
 * whose trains had all run when the graph was built has none in the live mode; its {@link FeedTimespan} still knows
 * their last day.
 */
final class TimetableEnds {

    /** The network reach ignores days (#281), and a service without a calendar runs on every one. */
    private static final int NEVER = Integer.MAX_VALUE;

    private TimetableEnds() {}

    /** For each mode: source → its last day, of each feed with a trip the mode rides and each that ended before today. */
    static Map<NetworkMode, Map<String, Integer>> bySource(ServedGraph served, int todayEpochDay) {
        TimetableStore store = served.store();
        Map<NetworkMode, Map<String, Integer>> lastDays = new EnumMap<>(NetworkMode.class);
        for (NetworkMode mode : NetworkMode.values()) lastDays.put(mode, new HashMap<>());
        for (int trip = 0; trip < store.tripCount(); trip++) {
            // Trip IDs are canonical like stop IDs, so each names the feed it came from
            String source = StopIds.source(store.tripId(trip));
            for (NetworkMode mode : NetworkMode.values()) {
                if (store.ridesIn(mode, trip)) {
                    lastDays.get(mode).merge(source, lastDay(store, trip, mode), Math::max);
                }
            }
        }
        for (FeedTimespan feed : served.feeds()) {
            feed.lastTrainDay().stream().filter(lastDay -> lastDay < todayEpochDay).forEach(lastDay ->
                    lastDays.values().forEach(ofMode -> ofMode.putIfAbsent(feed.source(), lastDay)));
        }
        return lastDays;
    }

    /** Empty if no train ever left the station, or none is known to have. */
    static OptionalInt from(ServedGraph served, String stopId, NetworkMode mode, int todayEpochDay) {
        TimetableStore store = served.store();
        int[] trips = store.stations().indexOf(stopId).stream()
                .flatMap(station -> IntStream.range(store.departuresStart(station), store.departuresEnd(station)))
                .map(position -> store.tripOf(store.departureEventAt(position))).toArray();
        OptionalInt ridden = IntStream.of(trips).filter(trip -> store.ridesIn(mode, trip))
                .map(trip -> lastDay(store, trip, mode)).max();
        if (ridden.isPresent()) return ridden;
        // A station of several feeds has the ID of one, and an expired feed's trips are left for the theoretical mode
        return served.feeds().stream()
                .filter(feed -> feed.source().equals(StopIds.source(stopId)) || IntStream.of(trips)
                        .anyMatch(trip -> feed.source().equals(StopIds.source(store.tripId(trip)))))
                .flatMapToInt(feed -> feed.lastTrainDay().stream()).filter(lastDay -> lastDay < todayEpochDay).max();
    }

    private static int lastDay(TimetableStore store, int trip, NetworkMode mode) {
        ServiceDays days = store.dayPatterns().days(store.dayPattern(trip));
        return !mode.hasTimes() || days == ServiceDays.EVERY_DAY ? NEVER : days.lastEpochDay();
    }
}
