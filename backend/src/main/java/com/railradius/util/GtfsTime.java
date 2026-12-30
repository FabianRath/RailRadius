package com.railradius.util;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.Objects;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** GTFS times are int seconds since service-day midnight and may exceed 24 h. */
public final class GtfsTime {

    /** The clock on which the times of all feeds are compared (#242, {@code FeedClock}). */
    public static final ZoneId REFERENCE_ZONE = ZoneId.of("Europe/Berlin");
    public static final int SECONDS_PER_MINUTE = 60;
    private static final int SECONDS_PER_HOUR = 3600;
    public static final int MINUTES_PER_HOUR = 60;
    public static final int MINUTES_PER_DAY = 24 * 60;
    public static final int SECONDS_PER_DAY = MINUTES_PER_DAY * SECONDS_PER_MINUTE;
    /** A diff more negative than this is an overnight wrap, not a slightly earlier time in the data. */
    private static final int OVERNIGHT_WRAP_THRESHOLD_MINUTES = -60;

    private GtfsTime() {}

    /** Parses {@code H:MM[:SS]} (hours may exceed 23). Blank or malformed input gives 0. */
    public static int parseSeconds(String time) {
        if (time == null || time.isEmpty()) return 0;
        String[] parts = time.split(":");
        if (parts.length < 2) return 0;
        try {
            int hours = Integer.parseInt(parts[0].trim());
            int minutes = Integer.parseInt(parts[1].trim());
            int seconds = parts.length > 2 ? Integer.parseInt(parts[2].trim()) : 0;
            return hours * SECONDS_PER_HOUR + minutes * SECONDS_PER_MINUTE + seconds;
        } catch (NumberFormatException _) {
            return 0;
        }
    }

    /** The clock minute (0..1439) of a time, so a trip's 24:21 and another feed's 00:21 compare equal. */
    public static int minuteOfDay(int seconds) {
        return (seconds % SECONDS_PER_DAY) / SECONDS_PER_MINUTE;
    }

    /** Formats as {@code HH:MM:SS}; negative input gives {@code 00:00:00}. */
    public static String format(int seconds) {
        if (seconds < 0) return "00:00:00";
        return String.format("%02d:%02d:%02d", seconds / SECONDS_PER_HOUR,
                (seconds % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE, seconds % SECONDS_PER_MINUTE);
    }

    /**
     * Minutes from {@code fromSeconds} to {@code toSeconds} as a clock without seconds shows them, so a journey's legs
     * and waits add up to its whole time however many stops it has. Feeds restart times at midnight on some trips, so
     * a diff below -60 min is taken to cross midnight and gets +24 h.
     */
    public static int diffMinutes(int fromSeconds, int toSeconds) {
        int minutes = Math.floorDiv(toSeconds, SECONDS_PER_MINUTE) - Math.floorDiv(fromSeconds, SECONDS_PER_MINUTE);
        return minutes < OVERNIGHT_WRAP_THRESHOLD_MINUTES ? minutes + MINUTES_PER_DAY : minutes;
    }

    /**
     * How many service days after the arriving train's a train with this departure runs, if it is the first to leave
     * after the arrival: 1 after a wait past midnight, less than 0 if it left on an earlier service day.
     */
    public static int daysToDeparture(int arrivalSeconds, int departureSeconds) {
        return -Math.floorDiv(departureSeconds - arrivalSeconds, SECONDS_PER_DAY);
    }

    /**
     * The epoch days from {@code firstDay} to {@code lastDay} that start 23 or 25 hours after the day before them, not
     * 24, as the reference clock changes in between (#444). A service day starts 12 hours before its noon, as GTFS
     * counts its times. The search engine works them out for itself ({@code clock_change_days}).
     */
    public static IntStream clockChangeDays(int firstDay, int lastDay) {
        ZoneRules rules = REFERENCE_ZONE.getRules();
        Instant before = LocalDate.ofEpochDay(firstDay).atStartOfDay(REFERENCE_ZONE).toInstant();
        return Stream.iterate(rules.nextTransition(before), Objects::nonNull,
                        (ZoneOffsetTransition change) -> rules.nextTransition(change.getInstant()))
                .mapToInt(change -> (int) change.getDateTimeAfter().toLocalDate().toEpochDay())
                .takeWhile(day -> day <= lastDay);
    }

    /** Seconds from the arrival until a train with this departure leaves next, on whichever service day it runs. */
    public static int waitSeconds(int arrivalSeconds, int departureSeconds) {
        return Math.floorMod(departureSeconds - arrivalSeconds, SECONDS_PER_DAY);
    }

    /** {@link #waitSeconds} in minutes as {@link #diffMinutes} counts them. */
    public static int waitMinutes(int arrivalSeconds, int departureSeconds) {
        return diffMinutes(arrivalSeconds, arrivalSeconds + waitSeconds(arrivalSeconds, departureSeconds));
    }

    /** Formats a duration as {@code 2h 5m} or {@code 45m}; negative input gives {@code 0m}. */
    public static String formatDuration(int minutes) {
        int clamped = Math.max(0, minutes);
        int hours = clamped / MINUTES_PER_HOUR;
        int rest = clamped % MINUTES_PER_HOUR;
        return hours > 0 ? hours + "h " + rest + "m" : rest + "m";
    }
}
