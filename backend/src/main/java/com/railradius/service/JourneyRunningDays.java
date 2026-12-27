package com.railradius.service;

import com.railradius.dto.RunningDays;
import com.railradius.util.GtfsTime;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.LongStream;

/**
 * The days on which a whole journey runs, and their weekday summary for the connection panel. The search keeps a
 * journey's days as bits of its horizon ({@link SearchHorizon}), not as dates, so the dates are computed here, with
 * twin trips' days added, and only for the journeys it chooses from.
 */
final class JourneyRunningDays {

    // Below this, a weekday pattern would read as regular service
    private static final int MIN_PATTERN_DAYS = 4;
    // The next days it runs, listed by date; a longer list would no longer be read
    private static final int MAX_LISTED_DATES = 5;

    /**
     * The days, counted from the first train's service day, on which every ride so far runs; dayShift is how many
     * days after the first train the last ride runs, below 0 if it left on an earlier service day; arrivalSeconds when
     * it arrives.
     */
    record SoFar(ServiceDays days, int dayShift, int arrivalSeconds) {

        static final SoFar START = new SoFar(ServiceDays.EVERY_DAY, 0, 0);
    }

    /**
     * The days of one ride, from today on: those of its trip and its twins, counted on its service day.
     * breaksCommonDay is true for the ride that runs on none of the days on which all rides before it run, so the
     * journey has no common day from it on. dayShift is how many days after the first train it runs, legs how many
     * stops it rides on.
     */
    record RideDays(ServiceDays days, boolean breaksCommonDay, int dayShift, int legs) {}

    private JourneyRunningDays() {
    }

    /**
     * The journey's days after one more ride, from boardEvent to alightEvent of a trip, which runs on the service day
     * its wait leads to ({@link GtfsTime#daysToDeparture}). The ride's days are {@link TimetableStore#rideDays}: those
     * of its trip and its twins, within the search's horizon.
     */
    static SoFar withRide(SoFar before, TimetableStore store, int boardEvent, int alightEvent, TransitGraph graph,
                          SearchHorizon horizon) {
        int dayShift = before == SoFar.START ? 0 : before.dayShift()
                + GtfsTime.daysToDeparture(before.arrivalSeconds(), store.departureSeconds(boardEvent));
        ServiceDays rideDays = store.rideDays(boardEvent, alightEvent);
        // The first train's days from today on set the journey's dates (B31). A later train's past days don't count
        // either: a store loaded today doesn't hold them ({@link PastDays})
        ServiceDays days = before == SoFar.START ? graph.upcomingDays(rideDays, horizon)
                : rideDays.from(graph.todayEpochDay());
        return new SoFar(before.days().intersect(days, dayShift), dayShift, store.arrivalSeconds(alightEvent));
    }

    /** The days of the ride that turned before into after, both {@link #withRide} results. */
    static RideDays rideDays(SoFar before, SoFar after, TimetableStore store, int boardEvent, int alightEvent,
                             TransitGraph graph, SearchHorizon horizon) {
        boolean breaksCommonDay = !before.days().isEmpty() && after.days().isEmpty();
        return new RideDays(graph.upcomingDays(store.rideDays(boardEvent, alightEvent), horizon), breaksCommonDay,
                after.dayShift(), alightEvent - boardEvent);
    }

    /**
     * The weekdays it runs on, such as Mon–Fri, how many days, the next few dates and the last one. Each day counts
     * dayOffset days later: the day it departs on, when that is after the service day. A weekday counts if it runs on
     * at least half of its dates between the first and last day, so holidays don't break the pattern; with too few
     * days for a pattern there are no weekdays, which the page words as irregular. Empty without calendar data or days.
     */
    static Optional<RunningDays> describe(ServiceDays days, int dayOffset) {
        List<LocalDate> dates = days.epochDays().mapToObj(day -> LocalDate.ofEpochDay((long) day + dayOffset))
                .toList();
        if (dates.isEmpty()) return Optional.empty();
        List<Integer> weekdays = new ArrayList<>();
        if (dates.size() >= MIN_PATTERN_DAYS) {
            for (DayOfWeek weekday : DayOfWeek.values()) {
                long runs = dates.stream().filter(date -> date.getDayOfWeek() == weekday).count();
                long occurrences = LongStream.rangeClosed(dates.getFirst().toEpochDay(), dates.getLast().toEpochDay())
                        .mapToObj(LocalDate::ofEpochDay)
                        .filter(date -> date.getDayOfWeek() == weekday).count();
                if (runs > 0 && 2 * runs >= occurrences) weekdays.add(weekday.getValue());
            }
        }
        List<String> nextDates = dates.stream().limit(MAX_LISTED_DATES).map(LocalDate::toString).toList();
        return Optional.of(RunningDays.builder().weekdays(weekdays).dayCount(dates.size()).dates(nextDates)
                .lastDate(dates.getLast().toString()).build());
    }
}
