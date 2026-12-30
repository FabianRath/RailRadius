package com.railradius.service;

import com.railradius.dto.RunningDays;
import com.railradius.util.GtfsTime;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;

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
     * The days of one ride, those on which it is boarded from today on: its trip's and its twins', counted on its service
     * day.
     * breaksCommonDay is true for the ride that runs on none of the days on which all rides before it run, so the
     * journey has no common day from it on.
     */
    record RideDays(ServiceDays days, boolean breaksCommonDay) {}

    /** What {@link #withRide} adds: the journey's days after the ride, and the ride's own. */
    record Added(SoFar soFar, RideDays ride) {}

    private JourneyRunningDays() {
    }

    /**
     * The days after one more ride, from boardEvent to alightEvent of a trip, which runs on the service day its wait
     * leads to ({@link GtfsTime#daysToDeparture}). The ride's days are {@link TimetableStore#rideDays}: those of its
     * trip and its twins the mode rides, within the search's horizon. The journey has no day on which the clocks change
     * between the service days of two rides, as the wait would be an hour shorter or longer than shown (#444).
     */
    static Added withRide(SoFar before, TimetableStore store, int boardEvent, int alightEvent, TransitGraph graph,
                          SearchHorizon horizon, NetworkMode mode) {
        int dayShift = before == SoFar.START ? 0 : before.dayShift()
                + GtfsTime.daysToDeparture(before.arrivalSeconds(), store.departureSeconds(boardEvent));
        int today = graph.todayEpochDay();
        // The first train's service days from today on set the journey's dates (B31). A later one can have set off on a
        // day before and be boarded after as many midnights (#445)
        int firstDay = before == SoFar.START
                ? today : today - store.departureSeconds(boardEvent) / GtfsTime.SECONDS_PER_DAY;
        ServiceDays rideDays = store.rideDays(boardEvent, alightEvent, mode).from(firstDay);
        ServiceDays upcoming = horizon.upTo(rideDays, today);
        ServiceDays days = before == SoFar.START ? upcoming : rideDays;
        ServiceDays together = before.days().intersect(days, dayShift);
        SoFar after = new SoFar(together.minus(daysOverClockChange(together, before.dayShift(), dayShift)), dayShift,
                store.arrivalSeconds(alightEvent));
        boolean breaksCommonDay = !before.days().isEmpty() && after.days().isEmpty();
        return new Added(after, new RideDays(upcoming, breaksCommonDay));
    }

    /** Those of the days on which the clocks change between the days this many days later. */
    private static ServiceDays daysOverClockChange(ServiceDays days, int dayShift, int otherDayShift) {
        BitSet over = new BitSet();
        if (days == ServiceDays.EVERY_DAY || days.isEmpty() || dayShift == otherDayShift) {
            return ServiceDays.of(over, 0);
        }
        int earlier = Math.min(dayShift, otherDayShift);
        int later = Math.max(dayShift, otherDayShift);
        int firstDay = days.firstEpochDay();
        GtfsTime.clockChangeDays(firstDay + earlier + 1, days.lastEpochDay() + later).forEach(change ->
                over.set(Math.max(change - later - firstDay, 0), Math.max(change - earlier - firstDay, 0)));
        return ServiceDays.of(over, firstDay);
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
        List<Integer> weekdays = dates.size() >= MIN_PATTERN_DAYS ? patternWeekdays(dates) : List.of();
        List<String> nextDates = dates.stream().limit(MAX_LISTED_DATES).map(LocalDate::toString).toList();
        return Optional.of(RunningDays.builder().weekdays(weekdays).dayCount(dates.size()).dates(nextDates)
                .lastDate(dates.getLast().toString()).build());
    }

    /** The ISO weekdays with a run on at least half of their dates from the first to the last of these, ascending. */
    private static List<Integer> patternWeekdays(List<LocalDate> dates) {
        int[] runs = new int[DayOfWeek.values().length];
        int[] occurrences = new int[DayOfWeek.values().length];
        dates.forEach(date -> runs[date.getDayOfWeek().ordinal()]++);
        dates.getFirst().datesUntil(dates.getLast().plusDays(1))
                .forEach(date -> occurrences[date.getDayOfWeek().ordinal()]++);
        return Arrays.stream(DayOfWeek.values())
                .filter(day -> runs[day.ordinal()] > 0 && 2 * runs[day.ordinal()] >= occurrences[day.ordinal()])
                .map(DayOfWeek::getValue)
                .toList();
    }
}
