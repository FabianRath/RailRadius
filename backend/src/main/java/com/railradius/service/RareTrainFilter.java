package com.railradius.service;

import com.railradius.service.RailTripReader.RailTrip;
import com.railradius.util.GtfsTime;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

import static com.railradius.service.GtfsCsvReader.field;
import static com.railradius.service.GtfsCsvReader.intField;

/**
 * Drops trains that run on only a few days of their feed: one-off specials and leftovers of a timetable change, like
 * a night train that ran its first three days under another number. Being a bit faster than the regular train, they
 * would win the search, and the popup would show a train that hardly ever runs (B26).
 */
@Slf4j
final class RareTrainFilter {

    // Seasonal and weekly trains stay
    static final int MIN_RUNNING_DAYS = 8;
    // A weekly train's days in the 4 weeks the search looks ahead
    private static final int MIN_RUNNING_DAYS_SHORT_FEED = 4;
    private static final int DAYS_PER_WEEK = 7;

    /**
     * Feeds publish one train as several trips with different days, so the days are counted per train: the trips of
     * one route and train number (none for many feeds, B32) that leave the same first stop at the same time. The
     * departure keeps a rare timing variant of a regular train apart from it (B33).
     */
    private record Train(String routeId, String number, String firstStopId, int departureSeconds) {

        static Optional<Train> of(RailTrip trip, FirstDeparture firstDeparture) {
            if (firstDeparture == null) return Optional.empty();
            return Optional.of(new Train(trip.routeId(), trip.info().trainNumber(), firstDeparture.stopId(),
                    firstDeparture.departureSeconds()));
        }
    }

    private record FirstDeparture(String stopId, int departureSeconds, int sequence) {}

    private RareTrainFilter() {}

    /**
     * On how many days a train of the feed must run at least: as often as a weekly train in the weeks the feed covers,
     * at most {@link #MIN_RUNNING_DAYS}. In a feed of a month, that many days would drop every train that runs on
     * Saturdays only, and the trains of its holiday weeks. Past weeks count too, so the day of the load changes
     * nothing ({@link PastDays}).
     */
    static int minRunningDays(FeedValidity validity) {
        long days = validity.lastDay().toEpochDay() - validity.firstDay().toEpochDay() + 1;
        return Math.clamp(days / DAYS_PER_WEEK, MIN_RUNNING_DAYS_SHORT_FEED, MIN_RUNNING_DAYS);
    }

    /**
     * Removes the trips of every train that runs on fewer than {@code minRunningDays} days. A train with a trip that
     * has no calendar entry is kept, and so is a trip without stop_times. {@code servicesByRawId} is the feed's
     * calendar.
     */
    static void dropRareTrains(ZipFile zipFile, Map<String, RailTrip> trips, Map<String, ServiceDays> servicesByRawId,
                               Map<String, String> rawToCanonicalStop, int minRunningDays) throws IOException {
        Map<String, FirstDeparture> firstDepartures = firstDepartures(zipFile, trips, rawToCanonicalStop);
        Map<String, Train> trainByTripId = new HashMap<>();
        Map<Train, ServiceDays> daysByTrain = new HashMap<>();
        trips.forEach((tripId, trip) -> Train.of(trip, firstDepartures.get(tripId)).ifPresent(train -> {
            trainByTripId.put(tripId, train);
            ServiceDays days = trip.serviceId() != null ? servicesByRawId.get(trip.serviceId()) : null;
            daysByTrain.merge(train, days != null ? days : ServiceDays.EVERY_DAY, ServiceDays::union);
        }));
        Set<Train> rareTrains = daysByTrain.entrySet().stream()
                .filter(entry -> !runsOftenEnough(entry.getValue(), minRunningDays))
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());
        if (rareTrains.isEmpty()) return;
        int tripCount = trips.size();
        trips.keySet().removeIf(tripId -> rareTrains.contains(trainByTripId.get(tripId)));
        log.info("  Dropped {} trips of {} trains that run on fewer than {} days",
                tripCount - trips.size(), rareTrains.size(), minRunningDays);
    }

    static boolean runsOftenEnough(ServiceDays days, int minRunningDays) {
        return days == ServiceDays.EVERY_DAY || days.dayCount() >= minRunningDays;
    }

    /**
     * trip ID -> first stop and departure of each trip. The stop is canonical where known, so trips leaving from
     * different platforms of one station match.
     */
    private static Map<String, FirstDeparture> firstDepartures(ZipFile zipFile, Map<String, RailTrip> trips,
                                                               Map<String, String> rawToCanonicalStop)
            throws IOException {
        Map<String, FirstDeparture> firstDepartures = new HashMap<>();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "stop_times.txt")) {
            int tripCol = csv.column("trip_id");
            int stopCol = csv.column("stop_id");
            int sequenceCol = csv.column("stop_sequence");
            int departureCol = csv.column("departure_time");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String tripId = field(row, tripCol);
                String stopId = field(row, stopCol);
                if (tripId == null || stopId == null || !trips.containsKey(tripId)) continue;
                int sequence = intField(row, sequenceCol);
                FirstDeparture known = firstDepartures.get(tripId);
                if (known != null && known.sequence() <= sequence) continue;
                firstDepartures.put(tripId, new FirstDeparture(rawToCanonicalStop.getOrDefault(stopId, stopId),
                        GtfsTime.parseSeconds(field(row, departureCol)), sequence));
            }
        }
        return firstDepartures;
    }
}
