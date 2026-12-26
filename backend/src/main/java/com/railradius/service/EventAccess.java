package com.railradius.service;

import java.util.List;

/**
 * Where passengers may not board or not leave a trip ({@link StopAccess}), over a store's stop events: event e in bit
 * e % 64 of word e / 64. The words are not copied.
 */
record EventAccess(long[] noBoarding, long[] noAlighting) {

    static EventAccess allOpen(int eventCount) {
        return new EventAccess(words(eventCount), words(eventCount));
    }

    /** The access of the trips' stops, the trips' events one after the other. */
    static EventAccess of(List<MergedTrips.Trip> trips, int[] tripFirstEvent) {
        EventAccess access = allOpen(tripFirstEvent[trips.size()]);
        for (int trip = 0; trip < trips.size(); trip++) {
            for (int stop = 0; stop < trips.get(trip).stopCount(); stop++) {
                byte stopAccess = trips.get(trip).access(stop);
                access.set(tripFirstEvent[trip] + stop, !StopAccess.mayBoard(stopAccess),
                        !StopAccess.mayAlight(stopAccess));
            }
        }
        return access;
    }

    boolean mayBoard(int event) {
        return (noBoarding[event / Long.SIZE] & 1L << event) == 0;
    }

    boolean mayAlight(int event) {
        return (noAlighting[event / Long.SIZE] & 1L << event) == 0;
    }

    /** The access of the events from firstEvent on, the first of them numbered 0. */
    EventAccess range(int firstEvent, int eventCount) {
        EventAccess range = allOpen(eventCount);
        for (int event = 0; event < eventCount; event++) {
            range.set(event, !mayBoard(firstEvent + event), !mayAlight(firstEvent + event));
        }
        return range;
    }

    /** The access of the events that newEvent gives a number of 0 or more, by that number. */
    EventAccess renumbered(int[] newEvent, int eventCount) {
        EventAccess renumbered = allOpen(eventCount);
        for (int event = 0; event < newEvent.length; event++) {
            if (newEvent[event] >= 0) renumbered.set(newEvent[event], !mayBoard(event), !mayAlight(event));
        }
        return renumbered;
    }

    private void set(int event, boolean boardingForbidden, boolean alightingForbidden) {
        if (boardingForbidden) noBoarding[event / Long.SIZE] |= 1L << event;
        if (alightingForbidden) noAlighting[event / Long.SIZE] |= 1L << event;
    }

    private static long[] words(int eventCount) {
        return new long[(eventCount + Long.SIZE - 1) / Long.SIZE];
    }
}
