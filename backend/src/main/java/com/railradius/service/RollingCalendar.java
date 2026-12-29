package com.railradius.service;

import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/**
 * The calendar of an expired feed in the theoretical mode (#241, #280): each service runs, from today for a year
 * ({@link #ROLLED_DAYS}), on every weekday it ran on at least once in the feed's last 4 weeks. Once is enough, so a
 * holiday in those weeks doesn't take its weekday away for a year; one-off trains were dropped before as rare
 * ({@link RareTrainFilter}). The days are real dates, so the per-ride day sets (B33), the common-day check and the
 * next dates (#186) work as for any feed; the dates are made up, the weekday pattern is not,
 * so the trips count as estimated ({@link TimetableStore#isEstimated}).
 */
final class RollingCalendar {

    private static final int DAYS_PER_WEEK = 7;
    private static final int PATTERN_DAYS = 4 * DAYS_PER_WEEK;
    /**
     * How long the rolled days last: the whole timetable's look-ahead ({@link SearchHorizon#WHOLE_TIMETABLE}), so a
     * store, built once and served until the next load, also holds the 4 weeks ahead of a day up to 50 weeks later.
     */
    static final int ROLLED_DAYS = SearchHorizon.WHOLE_TIMETABLE_DAYS;

    private RollingCalendar() {
    }

    /** The services repeated from todayEpochDay on; lastEpochDay is the feed's last day, before today. */
    static Map<String, ServiceDays> repeated(Map<String, ServiceDays> services, int lastEpochDay, int todayEpochDay) {
        int patternStart = lastEpochDay - PATTERN_DAYS + 1;
        Map<String, ServiceDays> repeated = new HashMap<>();
        services.forEach((serviceId, days) -> repeated.put(serviceId, repeated(days, patternStart, todayEpochDay)));
        return repeated;
    }

    private static ServiceDays repeated(ServiceDays days, int patternStart, int todayEpochDay) {
        BitSet weekdays = new BitSet(DAYS_PER_WEEK);
        days.from(patternStart).epochDays().forEach(day -> weekdays.set(Math.floorMod(day, DAYS_PER_WEEK)));
        BitSet rolling = new BitSet(ROLLED_DAYS);
        for (int offset = 0; offset < ROLLED_DAYS; offset++) {
            if (weekdays.get(Math.floorMod(todayEpochDay + offset, DAYS_PER_WEEK))) rolling.set(offset);
        }
        return ServiceDays.of(rolling, todayEpochDay);
    }
}
