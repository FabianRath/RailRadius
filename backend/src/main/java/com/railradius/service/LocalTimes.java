package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * Times on the reference clock ({@link GtfsTime#REFERENCE_ZONE}) as a station's clocks show them (#242). Only
 * journeys use it, which the server builds.
 */
final class LocalTimes {

    private LocalTimes() {
    }

    /**
     * The moment referenceSeconds into service day serviceEpochDay of the reference clock, in seconds after the
     * midnight of that day in timeZone: more than a day for a moment on a later local date, negative on an earlier
     * one. A null timeZone is the reference zone.
     */
    static int localSeconds(String timeZone, int referenceSeconds, int serviceEpochDay) {
        if (timeZone == null || timeZone.equals(GtfsTime.REFERENCE_ZONE.getId())) return referenceSeconds;
        ZonedDateTime moment = FeedClock.startOfReferenceDay(serviceEpochDay).plusSeconds(referenceSeconds)
                .atZone(ZoneId.of(timeZone));
        long days = moment.toLocalDate().toEpochDay() - serviceEpochDay;
        return Math.toIntExact(days * GtfsTime.SECONDS_PER_DAY + moment.toLocalTime().toSecondOfDay());
    }
}
