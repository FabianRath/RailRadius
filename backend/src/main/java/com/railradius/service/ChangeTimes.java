package com.railradius.service;

import java.io.IOException;

/**
 * The least minutes the changes of a {@link TimetableStore} take besides the visitor's own minimum wait (#422): each
 * station's minimum, and for the departures with check-in a longer one, event e's in bit e % 64 of word e / 64. Those
 * are the Channel trains' and, with their operator's minutes, the trains of a feed whose values hold for its own trains
 * only ({@link ChangeTimeRules}). The minutes are unsigned bytes by station index, 0 where none is needed; the arrays
 * are not copied.
 */
record ChangeTimes(byte[] stationMinutes, byte[] checkInMinutes, long[] checkInDepartures) {

    static final int MAX_MINUTES = 0xFF;

    static ChangeTimes none(int stationCount, int eventCount) {
        return new ChangeTimes(new byte[stationCount], new byte[stationCount],
                new long[Math.ceilDiv(eventCount, Long.SIZE)]);
    }

    int stationMinutes(int station) {
        return Byte.toUnsignedInt(stationMinutes[station]);
    }

    /** 0 for a station where no departure has check-in. */
    int checkInMinutes(int station) {
        return Byte.toUnsignedInt(checkInMinutes[station]);
    }

    boolean hasCheckIn(int event) {
        return (checkInDepartures[event / Long.SIZE] & 1L << event) != 0;
    }

    /** The least minutes a change onto the departure at the station takes, 0 if none. */
    int leastMinutes(int station, int departureEvent) {
        int minutes = stationMinutes(station);
        return hasCheckIn(departureEvent) ? Math.max(minutes, checkInMinutes(station)) : minutes;
    }

    void writeTo(BinaryBlocks.Writer out) throws IOException {
        out.bytes(stationMinutes);
        out.bytes(checkInMinutes);
        out.longs(checkInDepartures);
    }

    static ChangeTimes readFrom(BinaryBlocks.Reader in) throws IOException {
        return new ChangeTimes(in.bytes(), in.bytes(), in.longs());
    }
}
