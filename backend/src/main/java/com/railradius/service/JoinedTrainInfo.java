package com.railradius.service;

import com.railradius.util.ResourceLines;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * What a train joined from parts ({@link ThroughTrains}) shows: the first part's number, with those of later parts that
 * differ, as the part writes it that has its category ("RJ 383", not "383"); the last part's direction; all operators,
 * several by their short names ({@code operator-short-names.txt}).
 * Under one number it is one train from end to end, else a train that goes on as another: whoever leaves before that
 * sees the direction of the part they ride, as a Melbourne train into the city shows the city, not the suburb it
 * serves next.
 */
final class JoinedTrainInfo {

    private static final String SEPARATOR = " / ";
    private static final Map<String, String> SHORT_NAMES = ResourceLines.read("/operator-short-names.txt").stream()
            .map(line -> line.split(";", 2)).collect(Collectors.toUnmodifiableMap(name -> name[0], name -> name[1]));

    private JoinedTrainInfo() {}

    /** A part's info, its bare train number ({@link TrainNumber}, null if it has none), and where and when it ends. */
    record Part(TripInfo info, String number, String lastStation, int endSeconds) {}

    static TripInfo of(List<Part> parts) {
        Map<String, String> shownByNumber = new LinkedHashMap<>();
        for (Part part : parts) {
            String shown = part.info().trainNumber();
            if (shown == null) continue;
            shownByNumber.merge(Objects.requireNonNullElse(part.number(), shown), shown,
                    (first, later) -> hasCategory(first) || !hasCategory(later) ? first : later);
        }
        return new TripInfo(shownByNumber.isEmpty() ? null : String.join(SEPARATOR, shownByNumber.values()),
                parts.getLast().info().headsign(),
                operators(parts.stream().map(Part::info).toList()), earlierHeadsigns(parts));
    }

    /** Whether the number says what train it is ("RJ 383"), as not every feed's does ("383"). */
    private static boolean hasCategory(String trainNumber) {
        return Character.isLetter(trainNumber.charAt(0));
    }

    /** For each part that goes on as a train of another number or of none, its own direction. */
    private static List<TripInfo.EarlierHeadsign> earlierHeadsigns(List<Part> parts) {
        List<TripInfo.EarlierHeadsign> headsigns = new ArrayList<>();
        for (int i = 0; i + 1 < parts.size(); i++) {
            Part part = parts.get(i);
            if (part.number() != null && part.number().equals(parts.get(i + 1).number())) continue;
            headsigns.add(new TripInfo.EarlierHeadsign(part.endSeconds(),
                    Objects.requireNonNullElse(part.info().headsign(), part.lastStation())));
        }
        return headsigns;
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
