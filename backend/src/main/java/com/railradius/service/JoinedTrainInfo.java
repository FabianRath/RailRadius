package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * What a train joined from parts ({@link ThroughTrains}) shows: the first part's number, with those of later parts that
 * differ; the last part's direction; all operators, several by their short names ({@code operator-short-names.txt}).
 */
final class JoinedTrainInfo {

    private static final String SEPARATOR = " / ";
    private static final Map<String, String> SHORT_NAMES = ResourceLines.read("/operator-short-names.txt").stream()
            .map(line -> line.split(";", 2)).collect(Collectors.toUnmodifiableMap(name -> name[0], name -> name[1]));

    private JoinedTrainInfo() {}

    /** numbers are the parts' bare train numbers ({@link TrainNumber}), null where a part has none. */
    static TripInfo of(List<TripInfo> parts, List<String> numbers, String lastStation) {
        Map<String, String> shownByNumber = new LinkedHashMap<>();
        for (int i = 0; i < parts.size(); i++) {
            String shown = parts.get(i).trainNumber();
            if (shown != null) shownByNumber.putIfAbsent(Objects.requireNonNullElse(numbers.get(i), shown), shown);
        }
        String headsign = parts.getLast().headsign();
        if (headsign == null && parts.getFirst().headsign() != null) headsign = lastStation;
        return new TripInfo(shownByNumber.isEmpty() ? null : String.join(SEPARATOR, shownByNumber.values()), headsign,
                operators(parts));
    }

    private static String operators(List<TripInfo> parts) {
        List<String> names = parts.stream().map(TripInfo::operator).filter(Objects::nonNull).distinct().toList();
        if (names.isEmpty()) return null;
        // One operator keeps the name that its trains in one part show
        if (names.size() == 1) return names.getFirst();
        return names.stream().map(name -> SHORT_NAMES.getOrDefault(name, name)).distinct()
                .collect(Collectors.joining(SEPARATOR));
    }
}
