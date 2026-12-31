package com.railradius.service;

import com.railradius.util.StopIds;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * Until when each feed's timetable goes (#421), so that a daily train of one that ends soon doesn't look rare: not its
 * very last train as in {@link TimetableEnds}, but the last day of more than leftovers. A feed's trips follow each other
 * within a region: per such run its first trip, and the epoch day the feed's timetable ends on, or {@link #NO_END}. The
 * arrays are not copied.
 */
record FeedEnds(int[] firstTrip, int[] lastDay) {

    /** The last day of a feed whose trains have no calendar. */
    static final int NO_END = Integer.MAX_VALUE;

    // A day with fewer than a tenth of the trains of the feed's busiest one is after its end: a few trains can have
    // dates for months more. The quietest holidays have more
    private static final int BUSIEST_DAY_DIVISOR = 10;

    /** From the trips' IDs, which name their feed, and the days they run on. */
    static FeedEnds of(PackedStrings tripIds, int[] tripDayPattern, DayPatterns dayPatterns) {
        IntList firstTrip = new IntList();
        List<String> runFeed = new ArrayList<>();
        Map<String, Map<Integer, Integer>> tripsByPattern = new HashMap<>();
        Map<Integer, Integer> trips = Map.of();
        byte[] prefix = null;
        for (int trip = 0; trip < tripIds.size(); trip++) {
            if (prefix == null || !tripIds.startsWith(trip, prefix)) {
                String feed = StopIds.source(tripIds.get(trip));
                prefix = StopIds.of(feed, "").getBytes(StandardCharsets.UTF_8);
                trips = tripsByPattern.computeIfAbsent(feed, source -> new HashMap<>());
                firstTrip.add(trip);
                runFeed.add(feed);
            }
            trips.merge(tripDayPattern[trip], 1, Integer::sum);
        }
        Map<String, Integer> lastDay = new HashMap<>();
        tripsByPattern.forEach((feed, counts) -> lastDay.put(feed, lastDay(counts, dayPatterns)));
        return new FeedEnds(firstTrip.toArray(), runFeed.stream().mapToInt(lastDay::get).toArray());
    }

    /** The last day with enough of the trips, given as their number per day pattern. */
    private static int lastDay(Map<Integer, Integer> tripsByPattern, DayPatterns dayPatterns) {
        List<ServiceDays> patterns = tripsByPattern.keySet().stream().map(dayPatterns::days)
                .filter(days -> days != ServiceDays.EVERY_DAY && !days.isEmpty()).toList();
        int everyDay = tripsByPattern.entrySet().stream()
                .filter(entry -> dayPatterns.days(entry.getKey()) == ServiceDays.EVERY_DAY)
                .mapToInt(Map.Entry::getValue).sum();
        if (patterns.isEmpty()) return NO_END;
        int firstDay = patterns.stream().mapToInt(ServiceDays::firstEpochDay).min().orElseThrow();
        int[] trains = new int[patterns.stream().mapToInt(ServiceDays::lastEpochDay).max().orElseThrow() - firstDay + 1];
        Arrays.fill(trains, everyDay);
        tripsByPattern.forEach((pattern, count) -> {
            ServiceDays days = dayPatterns.days(pattern);
            if (days != ServiceDays.EVERY_DAY) days.epochDays().forEach(day -> trains[day - firstDay] += count);
        });
        int busiest = Arrays.stream(trains).max().orElseThrow();
        if (isBeforeTheEnd(everyDay, busiest)) return NO_END;
        return firstDay + IntStream.range(0, trains.length).filter(day -> isBeforeTheEnd(trains[day], busiest))
                .max().orElseThrow();
    }

    private static boolean isBeforeTheEnd(int trains, int busiest) {
        return trains * BUSIEST_DAY_DIVISOR >= busiest;
    }

    /** The runs of the trips from first to before end, counted from first on. */
    FeedEnds within(int first, int end) {
        int[] runs = IntStream.range(0, firstTrip.length)
                .filter(run -> firstTrip[run] < end && (run + 1 == firstTrip.length || firstTrip[run + 1] > first))
                .toArray();
        return new FeedEnds(Arrays.stream(runs).map(run -> Math.max(firstTrip[run] - first, 0)).toArray(),
                Arrays.stream(runs).map(run -> lastDay[run]).toArray());
    }
}
