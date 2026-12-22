package com.railradius.service;

import java.time.LocalDate;
import java.util.IntSummaryStatistics;
import java.util.Map;
import java.util.Optional;

/**
 * The first and last day any service of a feed runs. Read from the calendar of the whole feed, not only its rail
 * trips.
 */
record FeedValidity(LocalDate firstDay, LocalDate lastDay) {

    /**
     * {@code calendar} as read by {@link ServiceCalendarReader#load}; empty if the feed has none or no service runs on
     * any day.
     */
    static Optional<FeedValidity> of(Map<String, ServiceDays> calendar) {
        IntSummaryStatistics days = calendar.values().stream()
                .flatMapToInt(ServiceDays::epochDays)
                .summaryStatistics();
        if (days.getCount() == 0) return Optional.empty();
        return Optional.of(new FeedValidity(LocalDate.ofEpochDay(days.getMin()), LocalDate.ofEpochDay(days.getMax())));
    }
}
