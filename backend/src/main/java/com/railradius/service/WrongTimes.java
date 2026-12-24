package com.railradius.service;

import com.railradius.model.Connection;
import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Trips of a few days with a wrong time in their feed: faster than any train on a hop that others of the feed cover in
 * a possible time. Eurostar's 9434 of 1 January reaches Paris an hour early, 11 minutes after Brussels, and as the
 * fastest it would be the one shown. Where the trips with that wrong time run on more days together they stay: without
 * Amtrak's 4, wrong between two stops every day, Los Angeles-Chicago would have no train. Where all are too fast, a
 * stop is in the wrong place ({@link StationSanity}).
 */
@Slf4j
final class WrongTimes {

    private record Hop(String fromStopId, String toStopId) {

        private static Hop of(Connection connection) {
            return new Hop(connection.getFromStopId(), connection.getToStopId());
        }
    }

    private record Ride(Hop hop, int seconds) {}

    private WrongTimes() {}

    /** Removes such trips from the feed's trips; stations and services by their canonical IDs. */
    static void dropTrips(List<ParsedFeed.Trip> trips, Map<String, Station> stations,
                          Map<String, ServiceDays> services) {
        Set<Hop> tooFast = connections(trips).filter(connection -> isTooFast(connection, stations))
                .map(Hop::of).collect(Collectors.toSet());
        if (tooFast.isEmpty()) return;
        Set<Hop> possible = connections(trips)
                .filter(connection -> tooFast.contains(Hop.of(connection)) && !isTooFast(connection, stations))
                .map(Hop::of).collect(Collectors.toSet());
        int before = trips.size();
        // A daily train can be several trips, by period or by a clock change, all with the same wrong time
        Map<Ride, ServiceDays> daysByRide = new HashMap<>();
        trips.forEach(trip -> wrongRides(trip, possible, stations).forEach(ride ->
                daysByRide.merge(ride, daysOf(trip, services), ServiceDays::union)));
        trips.removeIf(trip -> wrongRides(trip, possible, stations).anyMatch(ride -> isRare(daysByRide.get(ride))));
        if (trips.size() < before) {
            log.warn("  Dropped {} trips with a wrong time: faster than any train where others are not",
                    before - trips.size());
        }
    }

    /** The trip's hops with a wrong time. */
    private static Stream<Ride> wrongRides(ParsedFeed.Trip trip, Set<Hop> possible, Map<String, Station> stations) {
        return trip.connections().stream()
                .filter(connection -> possible.contains(Hop.of(connection)) && isTooFast(connection, stations))
                .map(connection -> new Ride(Hop.of(connection),
                        connection.getArrivalTimeSeconds() - connection.getDepartureTimeSeconds()));
    }

    private static ServiceDays daysOf(ParsedFeed.Trip trip, Map<String, ServiceDays> services) {
        return trip.serviceId() == null ? ServiceDays.EVERY_DAY
                : services.getOrDefault(trip.serviceId(), ServiceDays.EVERY_DAY);
    }

    private static boolean isRare(ServiceDays days) {
        return days != ServiceDays.EVERY_DAY && days.dayCount() < RareTrainFilter.MIN_RUNNING_DAYS;
    }

    private static Stream<Connection> connections(List<ParsedFeed.Trip> trips) {
        return trips.stream().flatMap(trip -> trip.connections().stream());
    }

    private static boolean isTooFast(Connection connection, Map<String, Station> stations) {
        Station from = stations.get(connection.getFromStopId());
        Station to = stations.get(connection.getToStopId());
        return from != null && to != null && StationSanity.fasterThanAnyTrain(
                Coordinates.distanceMeters(from.getLatitude(), from.getLongitude(), to.getLatitude(),
                        to.getLongitude()),
                connection.getArrivalTimeSeconds() - connection.getDepartureTimeSeconds());
    }
}
