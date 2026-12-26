package com.railradius.service;

import java.time.LocalDate;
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
        int firstDay = Integer.MAX_VALUE;
        int lastDay = Integer.MIN_VALUE;
        for (ServiceDays days : calendar.values()) {
            if (days.dayCount() == 0) continue;
            firstDay = Math.min(firstDay, days.firstEpochDay());
            lastDay = Math.max(lastDay, days.lastEpochDay());
        }
        if (lastDay < firstDay) return Optional.empty();
        return Optional.of(new FeedValidity(LocalDate.ofEpochDay(firstDay), LocalDate.ofEpochDay(lastDay)));
    }
}
