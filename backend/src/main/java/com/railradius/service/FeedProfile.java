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

    /** A row of trips.txt by its raw IDs; serviceId is null if missing. */
    private record RailTrip(String id, String serviceId) {}

    /** The served stations by stop ID, the train days of departures, and the trips that have a stop. */
    private record StopTimes(Map<String, ServedPlace> stations, Map<Long, Integer> departures, Set<String> trips) {}

    static final int DAYS = 28;
    // Areas of ~2 km, so a departure is found again although its stop has another ID or moved a little
    private static final double AREAS_PER_DEGREE = 50;
    private static final int AREAS_PER_CIRCLE = 20_000;

    /** Empty if no service of the feed runs on any day. */
    static Optional<FeedProfile> read(ZipFile zipFile, String source, LocalDate today) throws IOException {
        Map<String, ServiceDays> calendar = ServiceCalendarReader.load(zipFile);
        if (FeedValidity.of(calendar).isEmpty()) return Optional.empty();
        List<RailTrip> railTrips = new ArrayList<>();
        RailServices services = RailServices.read(zipFile, source,
                (tripId, serviceId) -> railTrips.add(new RailTrip(tripId, serviceId)));
        FeedTimespan timespan = FeedTimespans.of(source, calendar, services).orElseThrow();
        LocalDate lastStart = timespan.validity().lastDay().minusDays(DAYS - 1);
        boolean ended = timespan.trains(today, DAYS) == 0;
        int firstDay = (int) (ended && lastStart.isBefore(today) ? lastStart : today).toEpochDay();
        Set<String> undatedTrips = new HashSet<>();
        Map<String, Integer> daysByTrip = daysByTrip(railTrips, calendar, firstDay, undatedTrips);

        GtfsStopLoader stopLoader = new GtfsStopLoader();
        Map<String, GtfsStopLoader.GtfsStop> stops = stopLoader.load(zipFile);
        // Read although no name is compared: the load drops a feed with a damaged translations.txt, so refuse it here
        stopLoader.applyOverrides(stops, source, StopNameTranslations.load(zipFile), new ArrayList<>());
        int shiftMinutes = FeedClock.read(zipFile, firstDay).shiftSeconds(firstDay) / GtfsTime.SECONDS_PER_MINUTE;
        StopTimes served = stopTimes(zipFile, stops, daysByTrip, shiftMinutes);
        undatedTrips.retainAll(served.trips());
        double broken = daysByTrip.size() - served.trips().size() + undatedTrips.size();
        return Optional.of(new FeedProfile(timespan, served.stations().values(), served.departures(),
                daysByTrip.isEmpty() ? 0 : broken / daysByTrip.size()));
    }

    /** What stop_times.txt says of the trips of daysByTrip, their times moved by shiftMinutes. */
    private static StopTimes stopTimes(ZipFile zipFile, Map<String, GtfsStopLoader.GtfsStop> stops,
                                       Map<String, Integer> daysByTrip, int shiftMinutes) throws IOException {
        Map<String, ServedPlace> stations = new HashMap<>();
        Map<Long, Integer> departures = new HashMap<>();
        Set<String> tripsWithStops = new HashSet<>();
        KnownIds tripIds = new KnownIds(daysByTrip.keySet());
        GtfsCsvReader.SharedTexts stopIds = new GtfsCsvReader.SharedTexts();
        try (GtfsCsvReader csv = GtfsCsvReader.open(zipFile, "stop_times.txt")) {
            int tripCol = csv.column("trip_id");
            int stopCol = csv.column("stop_id");
            int departureCol = csv.column("departure_time");
            while (csv.next()) {
                int trip = csv.indexIn(tripCol, tripIds);
                if (trip == KnownIds.UNKNOWN) continue;
                GtfsStopLoader.GtfsStop stop = stops.get(csv.sharedText(stopCol, stopIds));
                if (stop == null) continue;
                String tripId = tripIds.id(trip);
                tripsWithStops.add(tripId);
                GtfsStopLoader.GtfsStop parent = stops.getOrDefault(stop.parentStation(), stop);
                // As the loader does: without the parent's position the stop counts, without its own it is left out
                GtfsStopLoader.GtfsStop station = GtfsStopLoader.hasCoordinates(parent) ? parent : stop;
                if (!GtfsStopLoader.hasCoordinates(station)) continue;
                stations.computeIfAbsent(station.stopId(), id ->
                        new ServedPlace(id, station.name(), station.lat(), station.lon()));
                if (csv.isBlank(departureCol)) continue;
                int minute = GtfsTime.minuteOfDay(csv.seconds(departureCol)) + shiftMinutes;
                departures.merge(departureKey(station.lat(), station.lon(), minute), daysByTrip.get(tripId),
                        Integer::sum);
            }
        }
        return new StopTimes(stations, departures, tripsWithStops);
    }

    /**
     * Raw trip ID -> days it runs from firstDay on, for the feed's rail trips that run then. Adds the trips whose
     * service is not in the calendar to undatedTrips.
     */
    private static Map<String, Integer> daysByTrip(List<RailTrip> railTrips, Map<String, ServiceDays> calendar,
                                                   int firstDay, Set<String> undatedTrips) {
        Map<String, Integer> daysByTrip = new HashMap<>();
        for (RailTrip trip : railTrips) {
            ServiceDays service = calendar.get(trip.serviceId());
            int days = service == null ? DAYS : service.dayCountWithin(firstDay, DAYS);
            if (service == null) undatedTrips.add(trip.id());
            if (days > 0) daysByTrip.put(trip.id(), days);
        }
        return daysByTrip;
    }

    private static long departureKey(double latitude, double longitude, int minute) {
        long area = Math.round(latitude * AREAS_PER_DEGREE) * AREAS_PER_CIRCLE
                + Math.round(longitude * AREAS_PER_DEGREE);
        return area * GtfsTime.MINUTES_PER_DAY + Math.floorMod(minute, GtfsTime.MINUTES_PER_DAY);
    }

    /** By train days. */
    long departureCount() {
        return trainDays(departures);
    }

    /** The train days of departures such as {@link #departures}. */
    static long trainDays(Map<Long, Integer> departures) {
        return departures.values().stream().mapToLong(Integer::longValue).sum();
    }

    /** Trains a day of {@code trainDays} on {@link #DAYS} days. */
    static int perDay(int trainDays) {
        return Math.round((float) trainDays / DAYS);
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
            long area = Math.floorDiv(departure.getKey(), (long) GtfsTime.MINUTES_PER_DAY);
            int minute = Math.floorMod(departure.getKey(), GtfsTime.MINUTES_PER_DAY);
            long key = area * GtfsTime.MINUTES_PER_DAY + Math.floorMod(minute + minutes, GtfsTime.MINUTES_PER_DAY);
            moved += Math.min(departure.getValue(), added.getOrDefault(key, 0));
        }
        return moved;
    }

    /** The share of the station IDs that {@code later} still has. */
    double shareOfIdsKeptIn(FeedProfile later) {
        if (stations.isEmpty()) return 1;
        Set<String> ids = later.stations.stream().map(ServedPlace::id).collect(Collectors.toSet());
        return (double) stations.stream().filter(station -> ids.contains(station.id())).count() / stations.size();
    }
}
