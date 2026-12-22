package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.zip.ZipFile;

import static com.railradius.service.GtfsCsvReader.field;

/**
 * The rail trips of one feed that {@code frequencies.txt} runs at headways (#244: Bangkok's Airport Rail Link and Red
 * Lines). Such a trip's stop times only give the times between its stops: it runs once for each departure of its
 * windows, from {@code start_time} every {@code headway_secs} until before {@code end_time}. {@code exact_times}
 * makes no difference here, as both kinds are expanded the same way.
 */
record TripFrequencies(Map<String, List<Integer>> departuresByTrip) {

    static final TripFrequencies NONE = new TripFrequencies(Map.of());

    /** The windows of the trips whose raw ID passes {@code railTripId}, by that ID; none without a frequencies.txt. */
    static TripFrequencies load(ZipFile zipFile, Predicate<String> railTripId) throws IOException {
        if (GtfsCsvReader.findEntry(zipFile, "frequencies.txt").isEmpty()) return NONE;
        Map<String, List<Integer>> departures = new HashMap<>();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "frequencies.txt")) {
            int tripCol = csv.column("trip_id");
            int startCol = csv.column("start_time");
            int endCol = csv.column("end_time");
            int headwayCol = csv.column("headway_secs");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String tripId = field(row, tripCol);
                if (tripId == null || !railTripId.test(tripId)) continue;
                int startSeconds = GtfsTime.parseSeconds(field(row, startCol));
                int endSeconds = GtfsTime.parseSeconds(field(row, endCol));
                int headwaySeconds = GtfsCsvReader.parseInt(field(row, headwayCol));
                if (headwaySeconds <= 0) continue;
                List<Integer> trip = departures.computeIfAbsent(tripId, k -> new ArrayList<>());
                for (int seconds = startSeconds; seconds < endSeconds; seconds += headwaySeconds) trip.add(seconds);
            }
        }
        return new TripFrequencies(departures);
    }

    /** The trip's departures from its first stop, empty if it runs at its own stop times. */
    List<Integer> departuresOf(String rawTripId) {
        return departuresByTrip.getOrDefault(rawTripId, List.of());
    }
}
