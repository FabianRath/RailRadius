package com.railradius.service;

import com.railradius.util.StopIds;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

import static com.railradius.service.GtfsCsvReader.field;

/** The pairs of a feed's rail trips between which passengers stay seated ({@code transfer_type} 4 in transfers.txt). */
final class SeatTransfers {

    private static final String STAY_SEATED = "4";

    record Pair(String fromTripId, String toTripId) {}

    private SeatTransfers() {}

    /** The pairs by canonical trip ID. Empty without a transfers.txt, or with one that names no trips. */
    static List<Pair> load(ZipFile zipFile, String source, Set<String> railTripIds) throws IOException {
        if (GtfsCsvReader.findEntry(zipFile, "transfers.txt").isEmpty()) return List.of();
        List<Pair> pairs = new ArrayList<>();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "transfers.txt")) {
            int typeCol = csv.column("transfer_type");
            int fromCol = csv.column("from_trip_id");
            int toCol = csv.column("to_trip_id");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                if (!STAY_SEATED.equals(field(row, typeCol))) continue;
                String from = field(row, fromCol);
                String to = field(row, toCol);
                if (railTripIds.contains(from) && railTripIds.contains(to)) {
                    pairs.add(new Pair(StopIds.of(source, from), StopIds.of(source, to)));
                }
            }
        }
        return pairs;
    }

    /**
     * The pairs with each trip that a clock change split ({@link FeedClock}) as its parts, all with all: which of them
     * share a day shows when they are joined.
     */
    static List<Pair> ofParts(List<Pair> pairs, Set<String> tripIds) {
        if (pairs.isEmpty()) return pairs;
        Map<String, List<String>> parts = tripIds.stream().filter(id -> id.contains(FeedTripBuilder.PART_SEPARATOR))
                .collect(Collectors.groupingBy(id -> id.substring(0, id.lastIndexOf(FeedTripBuilder.PART_SEPARATOR))));
        return pairs.stream().flatMap(pair -> partsOf(pair.fromTripId(), tripIds, parts).stream()
                .flatMap(from -> partsOf(pair.toTripId(), tripIds, parts).stream().map(to -> new Pair(from, to))))
                .toList();
    }

    private static List<String> partsOf(String tripId, Set<String> tripIds, Map<String, List<String>> parts) {
        return tripIds.contains(tripId) ? List.of(tripId) : parts.getOrDefault(tripId, List.of());
    }
}
