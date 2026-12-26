package com.railradius.service;

import com.railradius.dto.OperatorEnd;

import java.io.IOException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipFile;

/**
 * How long a feed's trains run: the days of its calendar, and its main rail operators that stop before the last one
 * (B34), earliest first, and how many trains run on each day (#365). Read
 * from a zip by the update center, and stored with the served data so a server without zips knows it too.
 *
 * @param trainsPerDay one count for each day of {@code validity}
 */
record FeedTimespan(String source, FeedValidity validity, List<OperatorEnd> earlyEndingOperators,
                    List<Integer> trainsPerDay) {

    /** {@code calendar} as read by {@link ServiceCalendarReader#load}; empty if no service runs on any day. */
    static Optional<FeedTimespan> read(ZipFile zipFile, String source, Map<String, ServiceDays> calendar)
            throws IOException {
        if (FeedValidity.of(calendar).isEmpty()) return Optional.empty();
        return of(source, calendar, RailServices.read(zipFile, source));
    }

    /** Like {@link #read}, with the trains already counted. */
    static Optional<FeedTimespan> of(String source, Map<String, ServiceDays> calendar, RailServices services) {
        return FeedValidity.of(calendar).map(validity -> new FeedTimespan(source, validity,
                EarlyEndingOperators.of(services, calendar, validity.lastDay()),
                services.trainsPerDay(calendar, validity)));
    }

    /** The last day all of its main operators still run trains. */
    LocalDate trainsEnd() {
        return earlyEndingOperators.isEmpty()
                ? validity.lastDay() : earlyEndingOperators.getFirst().getLastServiceDate();
    }

    /** The trains on the {@code dayCount} days from {@code from} on; none on days outside {@code validity}. */
    int trains(LocalDate from, int dayCount) {
        long start = ChronoUnit.DAYS.between(validity.firstDay(), from);
        int first = Math.clamp(start, 0, trainsPerDay.size());
        int end = Math.clamp(start + dayCount, 0, trainsPerDay.size());
        return trainsPerDay.subList(first, end).stream().mapToInt(Integer::intValue).sum();
    }
}
