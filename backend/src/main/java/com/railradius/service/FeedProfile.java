package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

import static com.railradius.service.GtfsCsvReader.field;

/**
 * What a feed's rail trips serve in the next 4 weeks, or in the last 4 weeks of a feed that has ended: enough to tell
 * whether a new version of the feed lost trains, stations or its clock ({@link FeedGate}).
 *
 * @param stations   the served stations: a stop's parent if it has one, with the positions of station-overrides.txt
 * @param departures train days by {@link #departureKey}: the area of the stop and the minute of the day
 * @param brokenTripsShare the share of these trips without a stop or without a service in the calendar, which the
 *                   loader would run every day: signs of a file that was cut off
 */
record FeedProfile(FeedTimespan timespan, Collection<ServedPlace> stations, Map<Long, Integer> departures,
                   double brokenTripsShare) {

    static final int DAYS = 28;
    static final int MINUTES_PER_DAY = 24 * 60;
    // Areas of ~2 km, so a departure is found again although its stop has another ID or moved a little
    private static final double AREAS_PER_DEGREE = 50;
    private static final int AREAS_PER_CIRCLE = 20_000;

    /** Empty if no service of the feed runs on any day. */
    static Optional<FeedProfile> read(ZipFile zipFile, String source, LocalDate today) throws IOException {
        Map<String, ServiceDays> calendar = ServiceCalendarReader.load(zipFile);
        Optional<FeedTimespan> timespan = FeedTimespan.read(zipFile, source, calendar);
        if (timespan.isEmpty()) return Optional.empty();
        LocalDate lastStart = timespan.get().validity().lastDay().minusDays(DAYS - 1);
        boolean ended = timespan.get().trains(today, DAYS) == 0;
        int firstDay = (int) (ended && lastStart.isBefore(today) ? lastStart : today).toEpochDay();
        Set<String> undatedTrips = new HashSet<>();
        Map<String, Integer> daysByTrip = daysByTrip(zipFile, source, calendar, firstDay, undatedTrips);

        GtfsStopLoader stopLoader = new GtfsStopLoader();
        Map<String, GtfsStopLoader.GtfsStop> stops = stopLoader.load(zipFile);
        stopLoader.applyOverrides(stops, source, StopNameTranslations.load(zipFile), new ArrayList<>());
        int shiftMinutes = FeedClock.read(zipFile, firstDay).shiftSeconds(firstDay) / GtfsTime.SECONDS_PER_MINUTE;
        Map<String, ServedPlace> stations = new HashMap<>();
        Map<Long, Integer> departures = new HashMap<>();
        Set<String> tripsWithStops = new HashSet<>();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "stop_times.txt")) {
            int tripCol = csv.column("trip_id");
            int stopCol = csv.column("stop_id");
            int departureCol = csv.column("departure_time");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String tripId = field(row, tripCol);
                Integer days = daysByTrip.get(tripId);
                GtfsStopLoader.GtfsStop stop = days == null ? null : stops.get(field(row, stopCol));
                if (stop == null) continue;
                tripsWithStops.add(tripId);
                GtfsStopLoader.GtfsStop station = stops.getOrDefault(stop.parentStation(), stop);
                // The loader leaves out stops without a position too
                if (station.lat() == 0 && station.lon() == 0) continue;
                stations.computeIfAbsent(station.stopId(), id ->
                        new ServedPlace(id, station.name(), station.lat(), station.lon()));
                String departure = field(row, departureCol);
                if (departure == null) continue;
                int minute = GtfsTime.minuteOfDay(GtfsTime.parseSeconds(departure)) + shiftMinutes;
                departures.merge(departureKey(station.lat(), station.lon(), minute), days, Integer::sum);
            }
        }
        Set<String> undated = undatedTrips.stream().filter(tripsWithStops::contains).collect(Collectors.toSet());
        double broken = daysByTrip.size() - tripsWithStops.size() + undated.size();
        return Optional.of(new FeedProfile(timespan.get(), stations.values(), departures,
                daysByTrip.isEmpty() ? 0 : broken / daysByTrip.size()));
    }

    /**
     * Raw trip ID -> days it runs from firstDay on, for the feed's rail trips that run then. Adds the trips whose
     * service is not in the calendar to undatedTrips.
     */
    private static Map<String, Integer> daysByTrip(ZipFile zipFile, String source, Map<String, ServiceDays> calendar,
                                                   int firstDay, Set<String> undatedTrips) throws IOException {
        Set<String> routes = RailServices.railRoutes(zipFile, source).keySet();
        Set<String> placeholderTrips = new PlaceholderTrips().tripsOf(source);
        Map<String, Integer> daysByTrip = new HashMap<>();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "trips.txt")) {
            int routeCol = csv.column("route_id");
            int serviceCol = csv.column("service_id");
            int tripCol = csv.column("trip_id");
            for (String[] row = csv.next(); row != null; row = csv.next()) {
                String tripId = field(row, tripCol);
                if (tripId == null || !routes.contains(field(row, routeCol)) || placeholderTrips.contains(tripId)) {
                    continue;
                }
                ServiceDays service = calendar.get(field(row, serviceCol));
                int days = service == null ? DAYS : service.from(firstDay).before(firstDay + DAYS).dayCount();
                if (service == null) undatedTrips.add(tripId);
                if (days > 0) daysByTrip.put(tripId, days);
            }
        }
        return daysByTrip;
    }

    private static long departureKey(double latitude, double longitude, int minute) {
        long area = Math.round(latitude * AREAS_PER_DEGREE) * AREAS_PER_CIRCLE
                + Math.round(longitude * AREAS_PER_DEGREE);
        return area * MINUTES_PER_DAY + Math.floorMod(minute, MINUTES_PER_DAY);
    }

    /** By train days. */
    long departureCount() {
        return departures.values().stream().mapToLong(Integer::longValue).sum();
    }

    /** The departures of this feed that {@code other} lacks: their keys and the train days it has fewer. */
    Map<Long, Integer> departuresMissingIn(FeedProfile other) {
        Map<Long, Integer> missing = new HashMap<>();
        departures.forEach((key, days) -> {
            int fewer = days - other.departures.getOrDefault(key, 0);
            if (fewer > 0) missing.put(key, fewer);
        });
        return missing;
    }

    /** The train days of {@code gone} that {@code added} has at the same stops {@code minutes} later (or earlier). */
    static long movedTrainDays(Map<Long, Integer> gone, Map<Long, Integer> added, int minutes) {
        long moved = 0;
        for (Map.Entry<Long, Integer> departure : gone.entrySet()) {
            long area = Math.floorDiv(departure.getKey(), (long) MINUTES_PER_DAY);
            int minute = Math.floorMod(departure.getKey(), MINUTES_PER_DAY);
            long key = area * MINUTES_PER_DAY + Math.floorMod(minute + minutes, MINUTES_PER_DAY);
            moved += Math.min(departure.getValue(), added.getOrDefault(key, 0));
        }
        return moved;
    }

    /** The share of the station IDs that {@code later} still has. */
    double shareOfIdsKeptIn(FeedProfile later) {
        Set<String> ids = new HashSet<>(later.stations.stream().map(ServedPlace::id).toList());
        List<ServedPlace> own = List.copyOf(stations);
        if (own.isEmpty()) return 1;
        return (double) own.stream().filter(station -> ids.contains(station.id())).count() / own.size();
    }
}
