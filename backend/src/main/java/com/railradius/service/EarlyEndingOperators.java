package com.railradius.service;

import com.railradius.dto.OperatorEnd;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The main rail operators of a feed whose trains stop before the feed's last day. A calendar can run months longer
 * than its main operator's trains, e.g. when only the regional operators planned past a timetable change (B34).
 */
final class EarlyEndingOperators {

    // Below this share of a feed's rail trips an operator is a side line (a museum railway, an airport shuttle)
    private static final double MAIN_OPERATOR_MIN_TRIP_SHARE = 0.05;

    private EarlyEndingOperators() {}

    /** Earliest end first; empty if every main operator runs until {@code feedLastDay}. */
    static List<OperatorEnd> of(RailServices services, Map<String, ServiceDays> calendar, LocalDate feedLastDay) {
        int railTripCount = services.byOperator().values().stream().mapToInt(EarlyEndingOperators::tripCount).sum();
        return services.byOperator().entrySet().stream()
                .filter(entry -> tripCount(entry.getValue()) >= railTripCount * MAIN_OPERATOR_MIN_TRIP_SHARE)
                .flatMap(entry -> lastDay(entry.getValue().keySet(), calendar)
                        .filter(lastDay -> lastDay.isBefore(feedLastDay))
                        .map(lastDay -> new OperatorEnd(entry.getKey(), lastDay))
                        .stream())
                .sorted(Comparator.comparing(OperatorEnd::getLastServiceDate).thenComparing(OperatorEnd::getOperator))
                .toList();
    }

    private static int tripCount(Map<String, Integer> services) {
        return services.values().stream().mapToInt(Integer::intValue).sum();
    }

    /** Empty if none of the services runs on any day. */
    private static Optional<LocalDate> lastDay(Set<String> serviceIds, Map<String, ServiceDays> calendar) {
        return serviceIds.stream()
                .map(calendar::get)
                .filter(days -> days != null && !days.isEmpty())
                .map(days -> LocalDate.ofEpochDay(days.lastEpochDay()))
                .max(Comparator.naturalOrder());
    }
}
