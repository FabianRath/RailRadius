package com.railradius.service;

/**
 * How far ahead a search looks for the days its trains run (#274). By default the next 4 weeks, as exact dates
 * ({@link HorizonDays}); on request the whole timetable, about a year, as weekday × 6-week period
 * ({@link WeekPeriodDays}), which is slower and lets trains of the same weekdays in different weeks connect (B33).
 * Each horizon is a search of its own, so the cache keys on it ({@link SearchOptions}).
 */
public enum SearchHorizon {
    FOUR_WEEKS,
    WHOLE_TIMETABLE;

    /**
     * The horizon a request names as {@code 4w} or {@code all}; {@link #FOUR_WEEKS} when it names none.
     *
     * @throws SearchRefusal if it names another
     */
    public static SearchHorizon parse(String name) {
        if (name == null) return FOUR_WEEKS;
        return switch (name) {
            case "4w" -> FOUR_WEEKS;
            case "all" -> WHOLE_TIMETABLE;
            default -> throw SearchRefusal.invalid("The horizon must be 4w or all");
        };
    }

    /** As a request names it. */
    String paramValue() {
        return this == FOUR_WEEKS ? "4w" : "all";
    }

    /** The search's day mask of the service's days, as of today. */
    long mask(ServiceDays days, int todayEpochDay) {
        return this == FOUR_WEEKS ? HorizonDays.of(days, todayEpochDay) : WeekPeriodDays.of(days, todayEpochDay);
    }

    /** The mask as if every day ran dayShift (0 or 1) days later: a wait past midnight. */
    long movedForward(long mask, int dayShift) {
        return this == FOUR_WEEKS ? HorizonDays.movedForward(mask, dayShift)
                : WeekPeriodDays.movedForward(mask, dayShift);
    }

    /** The days from today on that the horizon holds: those the search compares, and the journey shows. */
    ServiceDays upcoming(ServiceDays days, int todayEpochDay) {
        ServiceDays fromToday = days.from(todayEpochDay);
        return this == FOUR_WEEKS ? fromToday.before(todayEpochDay + HorizonDays.HORIZON_DAYS) : fromToday;
    }
}
