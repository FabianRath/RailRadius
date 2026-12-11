package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * Times on the reference clock ({@link FeedClock#REFERENCE_ZONE}) as a station's clocks show them (#242). Only
 * journeys use it, which the server builds: the browser engine's class library has no time zone rules.
 */
final class LocalTimes {

    private static final long HALF_DAY_HOURS = 12;

    private LocalTimes() {
    }

    /**
     * The moment referenceSeconds into service day serviceEpochDay of the reference clock, in seconds after the
     * midnight of that day in timeZone: more than a day for a moment on a later local date, negative on an earlier
     * one. A null timeZone is the reference zone.
     */
    static int localSeconds(String timeZone, int referenceSeconds, int serviceEpochDay) {
        if (timeZone == null || timeZone.equals(FeedClock.REFERENCE_ZONE.getId())) return referenceSeconds;
        LocalDate serviceDay = LocalDate.ofEpochDay(serviceEpochDay);
        // GTFS counts a service day's times from noon minus 12 h, which differs from midnight on the days clocks change
        ZonedDateTime moment = serviceDay.atTime(LocalTime.NOON).atZone(FeedClock.REFERENCE_ZONE)
                .minusHours(HALF_DAY_HOURS).plusSeconds(referenceSeconds)
                .withZoneSameInstant(ZoneId.of(timeZone));
        long days = moment.toLocalDate().toEpochDay() - serviceEpochDay;
        return Math.toIntExact(days * GtfsTime.SECONDS_PER_DAY + moment.toLocalTime().toSecondOfDay());
    }
}
