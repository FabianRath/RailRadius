package com.railradius.service;

import com.railradius.util.StopIds;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

/**
 * The pairs of a feed's rail trips between which passengers stay seated: as transfers.txt says
 * ({@code transfer_type} 4), or at a listed place ({@link ThroughPlaces}).
 */
final class SeatTransfers {

    private static final String STAY_SEATED = "4";
    /** Between a trip's ID and the clock shift of one of its parts ({@link FeedClock}). */
    static final String PART_SEPARATOR = "@";

    /** {@code atPlace}: of a listed place, not of transfers.txt. */
    record Pair(String fromTripId, String toTripId, boolean atPlace) {}

    private SeatTransfers() {}

    /** The pairs of transfers.txt by canonical trip ID. Empty without one, or with one that names no trips. */
    static List<Pair> load(ZipFile zipFile, String source, Set<String> railTripIds) throws IOException {
        List<Pair> pairs = new ArrayList<>();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "transfers.txt")) {
            int typeCol = csv.column("transfer_type");
            int fromCol = csv.column("from_trip_id");
            int toCol = csv.column("to_trip_id");
            while (csv.next()) {
                if (!csv.isText(typeCol, STAY_SEATED)) continue;
                String from = csv.text(fromCol);
                String to = csv.text(toCol);
                if (railTripIds.contains(from) && railTripIds.contains(to)) {
                    pairs.add(new Pair(StopIds.of(source, from), StopIds.of(source, to), false));
                }
            }
        }
        return pairs;
    }

    /**
     * The pairs with each trip that a clock change split ({@link FeedClock}) as its parts, all with all: which of them
     * share a day shows when they are joined.
     */
    static List<Pair> ofParts(List<Pair> pairs, Stream<String> allTripIds) {
        if (pairs.isEmpty()) return pairs;
        // Only now: most feeds have no pairs, and collecting every trip ID of a large one costs
        Set<String> tripIds = allTripIds.collect(Collectors.toSet());
        Map<String, List<String>> parts = tripIds.stream().filter(id -> id.contains(PART_SEPARATOR))
                .collect(Collectors.groupingBy(id -> id.substring(0, id.lastIndexOf(PART_SEPARATOR))));
        return pairs.stream().flatMap(pair -> partsOf(pair.fromTripId(), tripIds, parts).stream()
                .flatMap(from -> partsOf(pair.toTripId(), tripIds, parts).stream()
                        .map(to -> new Pair(from, to, pair.atPlace()))))
                .toList();
    }

    private static List<String> partsOf(String tripId, Set<String> tripIds, Map<String, List<String>> parts) {
        return tripIds.contains(tripId) ? List.of(tripId) : parts.getOrDefault(tripId, List.of());
    }
}
