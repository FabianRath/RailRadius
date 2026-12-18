package com.railradius.service;

/**
 * The days a service runs as the search sees them: one bit per date of the 4 weeks from today on, bit 0 today (#274).
 * The search checks that every train of a journey runs on a common day (B33), and the horizon keeps that check exact
 * and cheap: over a whole year, exact dates gave tens of thousands of distinct day sets, so rides rarely covered each
 * other. Trains that only run later than the horizon are not boarded; the days shown for a journey end with it too
 * ({@link TransitGraph#upcomingDays}).
 */
final class HorizonDays {

    /** How many days from today on the search tells apart: its look-ahead. */
    static final int HORIZON_DAYS = 28;

    /** Every day of the horizon: a service without calendar data. */
    static final long ALL = (1L << HORIZON_DAYS) - 1;

    private HorizonDays() {
    }

    static long of(ServiceDays days, int todayEpochDay) {
        if (days == ServiceDays.EVERY_DAY) return ALL;
        int horizonEnd = todayEpochDay + HORIZON_DAYS;
        long mask = 0;
        for (int day : days.epochDays().filter(d -> d >= todayEpochDay && d < horizonEnd).toArray()) {
            mask |= 1L << (day - todayEpochDay);
        }
        return mask;
    }

    /**
     * The mask as if every day ran dayShift (0 or 1) days later: a wait past midnight. The horizon's last day moves
     * out of it.
     */
    static long movedForward(long mask, int dayShift) {
        return (mask << dayShift) & ALL;
    }
}
