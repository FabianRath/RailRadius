package com.railradius.service;

import java.util.List;

/**
 * What identifies a trip on the operator's own site. A field is null when the feed leaves it out. {@code earlier} is
 * empty but for a train joined from parts ({@link JoinedTrainInfo}).
 */
public record TripInfo(String trainNumber, String headsign, String operator, List<EarlierHeadsign> earlier) {

    /** The direction a joined train shows to passengers who leave it by endSeconds, where the part of its own ends. */
    record EarlierHeadsign(int endSeconds, String headsign) {}

    public TripInfo(String trainNumber, String headsign, String operator) {
        this(trainNumber, headsign, operator, List.of());
    }

    /** The direction for passengers who leave at arrivalSeconds, on the clock of the trip's own times. */
    String headsignUntil(int arrivalSeconds) {
        return earlier.stream().filter(part -> arrivalSeconds <= part.endSeconds()).findFirst()
                .map(EarlierHeadsign::headsign).orElse(headsign);
    }
}
