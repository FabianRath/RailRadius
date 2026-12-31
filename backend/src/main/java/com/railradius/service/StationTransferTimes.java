package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

/**
 * The least minutes a change at each of a feed's stations takes, as its transfers.txt publishes it (#422): the rows of
 * {@code transfer_type} 2 between stops of one station that name no trip or route. The stop's own rows and those from
 * one of its stops to another each give their median, and the larger counts: a single long walk between two platforms
 * is not every change's time.
 */
final class StationTransferTimes {

    private static final String MINIMUM_TIME = "2";
    private static final List<String> NARROWING_COLUMNS =
            List.of("from_trip_id", "to_trip_id", "from_route_id", "to_route_id");

    /** A station's rows of the stop's own time and of the time between two stops, in seconds. */
    private record Rows(List<Integer> own, List<Integer> between) {}

    private StationTransferTimes() {}

    /** The minutes by the station's canonical ID, at most {@link ChangeTimes#MAX_MINUTES}. */
    static Map<String, Integer> load(ZipFile zipFile, Map<String, String> rawToCanonical) throws IOException {
        Map<String, Rows> stations = new LinkedHashMap<>();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "transfers.txt")) {
            int typeCol = csv.column("transfer_type");
            int fromCol = csv.column("from_stop_id");
            int toCol = csv.column("to_stop_id");
            int timeCol = csv.column("min_transfer_time");
            int[] narrowing = NARROWING_COLUMNS.stream().mapToInt(csv::column).toArray();
            while (csv.next()) {
                if (!csv.isText(typeCol, MINIMUM_TIME)
                        || !Arrays.stream(narrowing).allMatch(csv::isBlank)) continue;
                int seconds = csv.number(timeCol);
                if (seconds <= 0) continue;
                String from = csv.text(fromCol);
                String to = csv.text(toCol);
                String station = rawToCanonical.get(from);
                if (station == null || !station.equals(rawToCanonical.get(to))) continue;
                Rows rows = stations.computeIfAbsent(station, id -> new Rows(new ArrayList<>(), new ArrayList<>()));
                (from.equals(to) ? rows.own() : rows.between()).add(seconds);
            }
        }
        Map<String, Integer> minutes = new HashMap<>();
        stations.forEach((station, rows) -> minutes.put(station, minutesOf(rows)));
        return minutes;
    }

    private static int minutesOf(Rows rows) {
        double seconds = Stream.of(rows.own(), rows.between()).filter(times -> !times.isEmpty())
                .mapToDouble(StationTransferTimes::median).max().orElse(0);
        return (int) Math.min(ChangeTimes.MAX_MINUTES, Math.ceil(seconds / GtfsTime.SECONDS_PER_MINUTE));
    }

    private static double median(List<Integer> times) {
        List<Integer> sorted = times.stream().sorted().toList();
        int half = sorted.size() / 2;
        return sorted.size() % 2 == 1 ? sorted.get(half) : (sorted.get(half - 1) + sorted.get(half)) / 2.0;
    }
}
