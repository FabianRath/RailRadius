package com.railradius.service;

import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.service.RailTripReader.RailTrip;
import com.railradius.util.GtfsTime;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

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
    // By how much works and holidays usually move a train, and less than the time between most lines' trains
    private static final int SAME_TRAIN_SECONDS = 10 * GtfsTime.SECONDS_PER_MINUTE;

    /**
     * Feeds publish one train as several trips with different days, so the days are counted per train: the trips of
     * one operator and train number that leave the same first stop within 10 minutes of each other. Where the trip has
     * no number (B32), of one route; with one the route is null, as it says nothing: Switzerland gives each timetable
     * of a train a route of its own.
     * The departure keeps a rare timing variant of a regular train apart from it (B33).
     */
    private record Departure(Place place, int departureSeconds) {}

    private record Place(Number train, String routeId, String firstStopId) {

        private Place onAnyRoute() {
            return new Place(train, null, firstStopId);
        }
    }

    /** An operator's train number, which most feeds give one train a day, others a line; null where there is none. */
    private record Number(String operator, String number) {}

    /** Where and when a trip leaves; the stop is a raw ID. */
    record FirstDeparture(String stopId, int departureSeconds) {}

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
     * calendar. A first stop is canonical where known, so trips leaving from different platforms of one station match.
     * <p>
     * A train whose number never runs twice on one day is one train at whatever times: works and holidays move a
     * regular train by minutes or shorten it for a few days, and it still runs on them (#400). So is one whose number
     * never leaves its first stop twice on one day: Hungary's feed cuts some of its InterCity trains in parts.
     */
    static void dropRareTrains(Map<String, FirstDeparture> firstDepartures, Map<String, RailTrip> trips,
                               Map<String, RailRoute> routes, Map<String, ServiceDays> servicesByRawId,
                               Map<String, String> rawToCanonicalStop, int minRunningDays) {
        Map<String, Departure> departureByTripId = new HashMap<>();
        Map<Place, NavigableMap<Integer, ServiceDays>> daysByDeparture = new HashMap<>();
        Map<Number, TrainDays> daysByNumber = new HashMap<>();
        Map<Place, TrainDays> daysByStart = new HashMap<>();
        trips.forEach((tripId, trip) -> {
            FirstDeparture first = firstDepartures.get(tripId);
            if (first == null) return;
            String ownNumber = numberOf(trip);
            Number train = new Number(trip.info().operator(), ownNumber != null ? ownNumber
                    : TrainNumber.ofRoute(routes.get(trip.routeId()).name()).orElse(null));
            Place place = new Place(train, ownNumber != null ? null : trip.routeId(),
                    rawToCanonicalStop.getOrDefault(first.stopId(), first.stopId()));
            departureByTripId.put(tripId, new Departure(place, first.departureSeconds()));
            ServiceDays known = trip.serviceId() != null ? servicesByRawId.get(trip.serviceId()) : null;
            ServiceDays days = known != null ? known : ServiceDays.EVERY_DAY;
            daysByDeparture.computeIfAbsent(place, key -> new TreeMap<>())
                    .merge(first.departureSeconds(), days, ServiceDays::union);
            if (train.number() == null) return;
            daysByNumber.merge(train, TrainDays.of(days), TrainDays::and);
            daysByStart.merge(place.onAnyRoute(), TrainDays.of(days), TrainDays::and);
        });
        Set<Departure> rareTrains = departureByTripId.values().stream().distinct()
                .filter(departure -> !runsOftenEnough(
                        daysAround(daysByDeparture.get(departure.place()), departure.departureSeconds()),
                        minRunningDays))
                .filter(departure -> departure.place().train().number() == null
                        || !daysByNumber.get(departure.place().train()).isRegularTrain(minRunningDays)
                        && !daysByStart.get(departure.place().onAnyRoute()).isRegularTrain(minRunningDays))
                .collect(Collectors.toSet());
        if (rareTrains.isEmpty()) return;
        int tripCount = trips.size();
        trips.keySet().removeIf(tripId -> rareTrains.contains(departureByTripId.get(tripId)));
        log.info("  Dropped {} trips of {} trains that run on fewer than {} days",
                tripCount - trips.size(), rareTrains.size(), minRunningDays);
    }

    /** The days on which a train leaves within 10 minutes of the time, which one of them does. */
    static ServiceDays daysAround(NavigableMap<Integer, ServiceDays> daysByDeparture, int departureSeconds) {
        return daysByDeparture.subMap(departureSeconds - SAME_TRAIN_SECONDS, true,
                departureSeconds + SAME_TRAIN_SECONDS, true).values().stream().reduce(ServiceDays::union).orElseThrow();
    }

    /** The trip's own number; SNCF's stands in the headsign, so only the shown one has it. */
    private static String numberOf(RailTrip trip) {
        return trip.feedNumber() != null ? trip.feedNumber() : trip.info().trainNumber();
    }

    static boolean runsOftenEnough(ServiceDays days, int minRunningDays) {
        return days == ServiceDays.EVERY_DAY || days.dayCount() >= minRunningDays;
    }
}
