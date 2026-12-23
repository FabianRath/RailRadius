package com.railradius.service;

import java.util.Arrays;
import java.util.function.IntPredicate;

/**
 * Per station what the station search ranks by and {@code /stats} counts: how many stations its trips run to without
 * a stop between, and how many trips stop there. Counted over the store's live trips, so in a store without past days
 * ({@link PastDays}) only over the trips that still run (#211), and not over an expired feed's, which only the
 * theoretical mode rides (#280).
 */
record StationCounts(int[] nextStationCount, int[] stoppingTripCount) {

    private static final int NOT_SEEN = -1;

    /** The counts of the parts' live trips. */
    static StationCounts of(TimetableStoreBuilder.Parts parts) {
        return of(parts, bits -> NetworkMode.LIVE.rides((byte) bits));
    }

    /** The counts of the parts' theoretical trips only, which the live counts leave out (#280). */
    static StationCounts ofTheoretical(TimetableStoreBuilder.Parts parts) {
        return of(parts, bits -> DataQuality.isTheoretical((byte) bits));
    }

    /** The counts of the trips whose {@link DataQuality#bits} counted accepts. */
    private static StationCounts of(TimetableStoreBuilder.Parts parts, IntPredicate counted) {
        int stationCount = parts.stations().size();
        boolean[] countedEvent = countedEvents(parts.tripFirstEvent(), parts.tripQuality(), counted);
        return new StationCounts(
                nextStationCounts(stationCount, parts, countedEvent),
                stoppingTripCounts(stationCount, parts.tripFirstEvent(), parts.evStation(), countedEvent));
    }

    private static boolean[] countedEvents(int[] tripFirstEvent, byte[] tripQuality, IntPredicate countedTrip) {
        boolean[] counted = new boolean[tripFirstEvent[tripFirstEvent.length - 1]];
        for (int trip = 0; trip + 1 < tripFirstEvent.length; trip++) {
            if (countedTrip.test(tripQuality[trip])) {
                Arrays.fill(counted, tripFirstEvent[trip], tripFirstEvent[trip + 1], true);
            }
        }
        return counted;
    }

    /** Only over the departures passengers may board: a station they can only leave at is no start. */
    private static int[] nextStationCounts(int stationCount, TimetableStoreBuilder.Parts parts,
                                           boolean[] countedEvent) {
        int[] depStart = parts.depStart();
        int[] depEvent = parts.depEvent();
        int[] counts = new int[stationCount];
        // The station that last counted each next station, so each counts once per station
        int[] countedBy = new int[stationCount];
        Arrays.fill(countedBy, NOT_SEEN);
        for (int station = 0; station < stationCount; station++) {
            for (int position = depStart[station]; position < depStart[station + 1]; position++) {
                if (!countedEvent[depEvent[position]] || !parts.access().mayBoard(depEvent[position])) continue;
                int next = parts.evStation()[depEvent[position] + 1];
                if (countedBy[next] == station) continue;
                countedBy[next] = station;
                counts[station]++;
            }
        }
        return counts;
    }

    private static int[] stoppingTripCounts(int stationCount, int[] tripFirstEvent, int[] evStation,
                                            boolean[] countedEvent) {
        int[] counts = new int[stationCount];
        // The trip that last counted each station, so a trip that stops there twice counts once
        int[] countedBy = new int[stationCount];
        Arrays.fill(countedBy, NOT_SEEN);
        for (int trip = 0; trip + 1 < tripFirstEvent.length; trip++) {
            for (int event = tripFirstEvent[trip]; event < tripFirstEvent[trip + 1]; event++) {
                if (!countedEvent[event]) break;
                int station = evStation[event];
                if (countedBy[station] == trip) continue;
                countedBy[station] = trip;
                counts[station]++;
            }
        }
        return counts;
    }
}
