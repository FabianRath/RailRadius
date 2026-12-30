package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

/**
 * Drops the days before today before a store is built (#45): a journey's days start with its first train's from today on
 * (B31), and today only moves forward. Only a train that passes midnight keeps as many days before today as it passes
 * midnights, as it can still be caught today (#445). Day patterns lose their other past days and merge where they
 * become equal; trips left with no day go, with their events and departures, keeping their order. What was
 * worked out from every day stays as it was: the regular departures ({@link RareTrainFilter#runsOftenEnough} counts
 * past days, so a train must not turn rare by the pruning). The trains the load dropped as rare were dropped before,
 * counting past days too. The {@link StationCounts} are counted over the kept trips, so a station whose trains have
 * all run counts none (#211).
 */
final class PastDays {

    /** The most days before today that are kept: no train of our feeds is under way for longer (engine/src/days.rs). */
    static final int MAX_KEPT = 4;
    private static final int DROPPED = -1;

    /** The store without the past days, and the trips it keeps as indices of those it was cut from, ascending. */
    record Pruned(TimetableStore store, int[] keptTrips) {}

    private PastDays() {
    }

    /** The store without the days before todayEpochDay and without the trips that run on none after. */
    static Pruned dropped(TimetableStoreBuilder.LaidOut built, int todayEpochDay) {
        TimetableStore.Parts parts = built.parts();
        DayPatterns.Builder upcoming = new DayPatterns.Builder();
        int tripCount = parts.tripDayPattern().length;
        int[] newPattern = newPatterns(parts, todayEpochDay, upcoming);
        int[] newEvent = new int[parts.evStation().length];
        Arrays.fill(newEvent, DROPPED);
        int[] tripFirstEvent = new int[tripCount + 1];
        IntList keptTrips = new IntList();
        int events = 0;
        for (int trip = 0; trip < tripCount; trip++) {
            if (newPattern[trip] == DROPPED) continue;
            tripFirstEvent[keptTrips.size()] = events;
            keptTrips.add(trip);
            for (int event = parts.tripFirstEvent()[trip]; event < parts.tripFirstEvent()[trip + 1]; event++) {
                newEvent[event] = events++;
            }
        }
        tripFirstEvent[keptTrips.size()] = events;
        int[] kept = keptTrips.toArray();
        TimetableStore.Parts cut = cut(parts, Arrays.copyOf(tripFirstEvent, kept.length + 1), kept, newEvent,
                newPattern, upcoming);
        long[] regular = keptRegularDepartures(built.regularDeparture(), newEvent, events);
        return new Pruned(TimetableStore.of(cut, regular), kept);
    }

    /** After how many midnights the trip leaves a stop for the last time. */
    private static int midnightsPassed(TimetableStore.Parts parts, int trip) {
        int lastDeparture = Arrays.stream(parts.evDepSec(), parts.tripFirstEvent()[trip],
                parts.tripFirstEvent()[trip + 1]).max().orElse(0);
        return Math.clamp(lastDeparture / GtfsTime.SECONDS_PER_DAY, 0, MAX_KEPT);
    }

    /**
     * Per trip its pattern's index among the upcoming ones, equal ones merged; {@link #DROPPED} if no day is left. Only
     * those a trip has are interned: the search takes no more than 65,536.
     */
    private static int[] newPatterns(TimetableStore.Parts parts, int todayEpochDay, DayPatterns.Builder upcoming) {
        DayPatterns patterns = parts.dayPatterns();
        // By the days before today that are kept, and by pattern
        Integer[][] known = new Integer[MAX_KEPT + 1][patterns.size()];
        int[] newPattern = new int[parts.tripDayPattern().length];
        for (int trip = 0; trip < newPattern.length; trip++) {
            int kept = midnightsPassed(parts, trip);
            int pattern = parts.tripDayPattern()[trip];
            if (known[kept][pattern] == null) {
                ServiceDays days = patterns.days(pattern).from(todayEpochDay - kept);
                known[kept][pattern] = days.isEmpty() ? DROPPED : upcoming.intern(days);
            }
            newPattern[trip] = known[kept][pattern];
        }
        return newPattern;
    }

    private static TimetableStore.Parts cut(TimetableStore.Parts parts, int[] tripFirstEvent,
                                             int[] keptTrips, int[] newEvent, int[] newPattern,
                                             DayPatterns.Builder upcoming) {
        int eventCount = tripFirstEvent[keptTrips.length];
        int[] tripDayPattern = new int[keptTrips.length];
        byte[] tripQuality = new byte[keptTrips.length];
        int[] tripRouteName = new int[keptTrips.length];
        List<String> tripIds = new ArrayList<>(keptTrips.length);
        for (int newTrip = 0; newTrip < keptTrips.length; newTrip++) {
            int trip = keptTrips[newTrip];
            tripDayPattern[newTrip] = newPattern[trip];
            tripQuality[newTrip] = parts.tripQuality()[trip];
            tripRouteName[newTrip] = parts.tripRouteName()[trip];
            tripIds.add(parts.tripIds().get(trip));
        }
        TimetableStoreBuilder.Departures departures = keptDepartures(parts, newEvent);
        return new TimetableStore.Parts(parts.stations(), tripFirstEvent,
                keptEvents(parts.evStation(), newEvent, eventCount),
                keptEvents(parts.evDepSec(), newEvent, eventCount),
                keptEvents(parts.evArrSec(), newEvent, eventCount), parts.access().renumbered(newEvent, eventCount),
                upcoming.build(), tripDayPattern, tripQuality, parts.routeNames(), tripRouteName,
                PackedStrings.of(tripIds), departures.start(), departures.events());
    }

    private static int[] keptEvents(int[] values, int[] newEvent, int eventCount) {
        int[] kept = new int[eventCount];
        for (int event = 0; event < values.length; event++) {
            if (newEvent[event] != DROPPED) kept[newEvent[event]] = values[event];
        }
        return kept;
    }

    // Kept events keep their order, so each station's kept departures are still in theirs
    private static TimetableStoreBuilder.Departures keptDepartures(TimetableStore.Parts parts, int[] newEvent) {
        int[] depStart = parts.depStart();
        int[] start = new int[depStart.length];
        int[] events = new int[parts.depEvent().length];
        int kept = 0;
        for (int station = 0; station + 1 < depStart.length; station++) {
            for (int position = depStart[station]; position < depStart[station + 1]; position++) {
                int event = newEvent[parts.depEvent()[position]];
                if (event == DROPPED) continue;
                events[kept++] = event;
            }
            start[station + 1] = kept;
        }
        return new TimetableStoreBuilder.Departures(start, Arrays.copyOf(events, kept));
    }

    private static long[] keptRegularDepartures(long[] regularDeparture, int[] newEvent, int eventCount) {
        BitSet regular = BitSet.valueOf(regularDeparture);
        BitSet kept = new BitSet(eventCount);
        for (int event = regular.nextSetBit(0); event >= 0; event = regular.nextSetBit(event + 1)) {
            if (newEvent[event] != DROPPED) kept.set(newEvent[event]);
        }
        // As many words as the events need, the trailing empty ones included
        return Arrays.copyOf(kept.toLongArray(), Math.ceilDiv(eventCount, Long.SIZE));
    }
}
