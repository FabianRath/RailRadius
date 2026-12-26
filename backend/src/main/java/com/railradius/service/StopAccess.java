package com.railradius.service;

/**
 * What passengers may do where a trip stops, from the feed's {@code pickup_type} and {@code drop_off_type}: one byte
 * per stop with the bits {@link #NO_BOARDING} and {@link #NO_ALIGHTING}. By arrangement (2 and 3) counts as allowed.
 */
final class StopAccess {

    static final byte OPEN = 0;
    static final byte NO_BOARDING = 1;
    static final byte NO_ALIGHTING = 2;
    /** The train passes or only stops for itself: no stop for passengers. */
    static final byte CLOSED = NO_BOARDING | NO_ALIGHTING;

    // The one GTFS value that forbids it
    private static final int NOT_AVAILABLE = 1;

    private StopAccess() {
    }

    /** The access of a stop time with these GTFS values, 0 where the feed gives none. */
    static byte of(int pickupType, int dropOffType) {
        return (byte) ((pickupType == NOT_AVAILABLE ? NO_BOARDING : OPEN)
                | (dropOffType == NOT_AVAILABLE ? NO_ALIGHTING : OPEN));
    }

    static boolean mayBoard(byte access) {
        return (access & NO_BOARDING) == 0;
    }

    static boolean mayAlight(byte access) {
        return (access & NO_ALIGHTING) == 0;
    }
}
