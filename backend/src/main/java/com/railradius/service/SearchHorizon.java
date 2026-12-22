package com.railradius.service;

/**
 * How far ahead a search looks for the days its trains run (#274). By default the next 4 weeks, as exact dates; on
 * request the whole timetable, about a year, as weekday × 6-week period, which is slower and lets trains of the same
 * weekdays in different weeks connect (B33). The engine compares the days as masks of the horizon
 * ({@code engine/src/days.rs}). Each horizon is a search of its own, so the cache keys on it ({@link SearchOptions}).
 */
public enum SearchHorizon {
    FOUR_WEEKS,
    WHOLE_TIMETABLE;

    /** How many days from today on {@link #FOUR_WEEKS} tells apart. */
    static final int FOUR_WEEKS_DAYS = 28;
    /** How many days from the Monday of today's week on {@link #WHOLE_TIMETABLE} tells apart: 9 periods of 6 weeks. */
    static final int WHOLE_TIMETABLE_DAYS = 9 * 6 * 7;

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

    /** The days from today on that the horizon holds: those the search compares, and the journey shows. */
    ServiceDays upcoming(ServiceDays days, int todayEpochDay) {
        ServiceDays fromToday = days.from(todayEpochDay);
        return this == FOUR_WEEKS ? fromToday.before(todayEpochDay + FOUR_WEEKS_DAYS) : fromToday;
    }
}
