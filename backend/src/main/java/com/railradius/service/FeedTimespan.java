package com.railradius.service;

import com.railradius.dto.OperatorEnd;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.OptionalInt;
import java.util.stream.IntStream;

/**
 * How long a feed's trains run: the days of its calendar, and its main rail operators that stop before the last one
 * (B34), earliest first, and how many trains run on each day (#365). Read
 * from a zip by the update center ({@link FeedTimespans}), and stored with the served data so a server without zips
 * knows it too.
 *
 * @param trainsPerDay one count for each day of {@code validity}
 */
record FeedTimespan(String source, FeedValidity validity, List<OperatorEnd> earlyEndingOperators,
                    List<Integer> trainsPerDay) {

    /** The last day all of its main operators still run trains. */
    LocalDate trainsEnd() {
        return earlyEndingOperators.isEmpty()
                ? validity.lastDay() : earlyEndingOperators.getFirst().getLastServiceDate();
    }

    /** The last day with a train, as an epoch day: buses can run on after it; empty if the feed has no trains. */
    OptionalInt lastTrainDay() {
        int firstDay = (int) validity.firstDay().toEpochDay();
        return IntStream.range(0, trainsPerDay.size()).filter(day -> trainsPerDay.get(day) > 0)
                .map(day -> firstDay + day).max();
    }

    /** The trains on the {@code dayCount} days from {@code from} on; none on days outside {@code validity}. */
    int trains(LocalDate from, int dayCount) {
        long start = ChronoUnit.DAYS.between(validity.firstDay(), from);
        int first = Math.clamp(start, 0, trainsPerDay.size());
        int end = Math.clamp(start + dayCount, 0, trainsPerDay.size());
        return trainsPerDay.subList(first, end).stream().mapToInt(Integer::intValue).sum();
    }
}
