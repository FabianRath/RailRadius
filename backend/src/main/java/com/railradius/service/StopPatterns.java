package com.railradius.service;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * The lines of the network reach (#281): every distinct stop pattern of the store's trips, theoretical ones included,
 * and after them those of the lines without timetable (#297) that no trip has too.
 * A pattern is a run of stops a trip rides without a missing leg, so a trip with a gap gives one per part, as the
 * timed search can't ride across the gap either. Trips with the same stations in the same order, where passengers may
 * board and leave alike, share one pattern, whatever their route, times or days; an express and a stopping train of
 * one route are two. Patterns are numbered as the trips first have them. Each keeps the events of one of its trips,
 * which name its line in a journey: of the live ones, else of the theoretical ones, the one that runs on the most days
 * from today on, and of equals the first. So a line is named after its usual train, not after the first of the day,
 * which in the store's order is often a night train (#486). A line without timetable names only a pattern no trip has.
 * <p>
 * A station's stops are positions {@code stopStart[station]} up to {@code stopStart[station + 1]} of
 * {@code stopPattern}/{@code stopOffset}: the pattern and the stop's offset in it, by pattern, then offset.
 */
final class StopPatterns {

    private final LineNetwork network;
    private final int timedPatternCount;
    private final int[] patternFirstEvent;
    private final int[] patternLength;
    private final int[] stopStart;
    private final int[] stopPattern;
    private final int[] stopOffset;

    private StopPatterns(LineNetwork network, IntList firstEvents, IntList lengths, int timedPatternCount) {
        this.network = network;
        this.timedPatternCount = timedPatternCount;
        this.patternFirstEvent = firstEvents.toArray();
        this.patternLength = lengths.toArray();
        int stationCount = network.stationCount();
        stopStart = new int[stationCount + 1];
        int stopCount = 0;
        for (int pattern = 0; pattern < patternFirstEvent.length; pattern++) {
            for (int offset = 0; offset < patternLength[pattern]; offset++) {
                stopStart[station(pattern, offset) + 1]++;
            }
            stopCount += patternLength[pattern];
        }
        Arrays.parallelPrefix(stopStart, Integer::sum);
        stopPattern = new int[stopCount];
        stopOffset = new int[stopCount];
        int[] next = Arrays.copyOf(stopStart, stationCount);
        for (int pattern = 0; pattern < patternFirstEvent.length; pattern++) {
            for (int offset = 0; offset < patternLength[pattern]; offset++) {
                int position = next[station(pattern, offset)]++;
                stopPattern[position] = pattern;
                stopOffset[position] = offset;
            }
        }
    }

    /** The patterns of the network's trips, in trip order; a trip's days count from todayEpochDay on. */
    static StopPatterns of(LineNetwork network, int todayEpochDay) {
        Map<IntArrayKey, Integer> seen = new HashMap<>();
        IntList firstEvents = new IntList();
        IntList lengths = new IntList();
        IntList namingTrips = new IntList();
        int timedPatternCount = 0;
        for (int trip = 0; trip < network.tripCount(); trip++) {
            int partStart = network.firstEvent(trip);
            int end = network.endEvent(trip);
            for (int event = partStart; event < end; event++) {
                if (event + 1 < end && network.hasLeg(event)) continue;
                int length = event + 1 - partStart;
                if (length > 1) {
                    Integer known = seen.putIfAbsent(stations(network, partStart, length), lengths.size());
                    if (known == null) {
                        firstEvents.add(partStart);
                        lengths.add(length);
                        namingTrips.add(trip);
                    } else if (namesBetter(network, trip, namingTrips.get(known), todayEpochDay)) {
                        firstEvents.set(known, partStart);
                        namingTrips.set(known, trip);
                    }
                }
                partStart = event + 1;
            }
            if (!network.isUntimed(trip)) timedPatternCount = lengths.size();
        }
        return new StopPatterns(network, firstEvents, lengths, timedPatternCount);
    }

    /** Whether the trip is to name a pattern that the other one, earlier in trip order, names so far. */
    private static boolean namesBetter(LineNetwork network, int trip, int other, int todayEpochDay) {
        if (network.isUntimed(trip)) return false;
        boolean theoretical = network.isTheoretical(trip);
        if (theoretical != network.isTheoretical(other)) return !theoretical;
        return network.dayCount(trip, todayEpochDay) > network.dayCount(other, todayEpochDay);
    }

    LineNetwork network() {
        return network;
    }

    /** The patterns of trips with times; those after them only lines without timetable have. */
    int timedPatternCount() {
        return timedPatternCount;
    }

    int patternCount() {
        return patternFirstEvent.length;
    }

    int length(int pattern) {
        return patternLength[pattern];
    }

    /** The station of the pattern's stop at this offset. */
    int station(int pattern, int offset) {
        return network.station(patternFirstEvent[pattern] + offset);
    }

    /** The network's event of the pattern's stop at this offset, on the trip that names the pattern. */
    int event(int pattern, int offset) {
        return patternFirstEvent[pattern] + offset;
    }

    /** First position of the station's stops. */
    int stopsStart(int station) {
        return stopStart[station];
    }

    /** One past the last position of the station's stops. */
    int stopsEnd(int station) {
        return stopStart[station + 1];
    }

    int patternAt(int position) {
        return stopPattern[position];
    }

    int offsetAt(int position) {
        return stopOffset[position];
    }

    long sizeBytes() {
        return (long) (patternFirstEvent.length * 2 + stopStart.length + stopPattern.length * 2) * Integer.BYTES;
    }

    /** The stations of the run of stops and, after them, where passengers may not board or not leave. */
    private static IntArrayKey stations(LineNetwork network, int firstEvent, int length) {
        IntList key = new IntList();
        for (int offset = 0; offset < length; offset++) key.add(network.station(firstEvent + offset));
        for (int offset = 0; offset < length; offset++) {
            if (!network.mayBoard(firstEvent + offset)) key.add(-1 - 2 * offset);
            if (!network.mayAlight(firstEvent + offset)) key.add(-2 - 2 * offset);
        }
        return new IntArrayKey(key.toArray());
    }
}
