package com.railradius.service;

import com.railradius.model.Connection;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * A trip's stops as passengers can use them. Feeds list places a train only passes (Finland's junctions, Swiss tunnels,
 * border points) as stops closed to passengers ({@link StopAccess}); the train runs straight through them. The last
 * step before the trips are laid out for the search, as {@link ThroughTrains} needs those places: the parts of a cut
 * train often meet at one, and a part that begins where nobody may board is useless only on its own.
 */
final class PassengerStops {

    /** Stops from one position to another, all at one station, and what passengers may do there. */
    private record Call(int from, int to, byte access) {

        private Call withAccess(byte newAccess) {
            return new Call(from, to, newAccess);
        }
    }

    private PassengerStops() {
    }

    /**
     * The trip without the stops closed to passengers, from the first where one may board to the last where one may
     * leave (before and after those nobody is on the train), and with stops that follow each other at one station
     * joined, as no leg runs from a station to itself and the train would end there. Empty if nobody can ride it.
     */
    static Optional<MergedTrips.Trip> of(MergedTrips.Trip trip) {
        if (trip.access().length == 0 && !callsTwiceInARow(trip.stationIndexes())) return Optional.of(trip);
        List<Call> calls = calls(trip);
        if (calls.size() < 2) return Optional.empty();
        // Nobody leaves at the first stop or boards at the last anyway: said or not, the trips are alike
        calls.set(0, calls.getFirst().withAccess(StopAccess.OPEN));
        calls.set(calls.size() - 1, calls.getLast().withAccess(StopAccess.OPEN));
        List<String> stops = new ArrayList<>(calls.size());
        int[] stationIndexes = new int[calls.size()];
        byte[] access = new byte[calls.size()];
        Connection[] legs = new Connection[calls.size() - 1];
        boolean allOpen = true;
        for (int i = 0; i < calls.size(); i++) {
            Call call = calls.get(i);
            stops.add(trip.stops().get(call.from()));
            stationIndexes[i] = trip.stationIndexes()[call.from()];
            access[i] = call.access();
            allOpen &= call.access() == StopAccess.OPEN;
            if (i > 0) legs[i - 1] = leg(trip.legConnections(), calls.get(i - 1).to(), call.from());
        }
        return Optional.of(new MergedTrips.Trip(trip.tripId(), stops, stationIndexes,
                allOpen ? StopAccess.ALL_OPEN : access, legs, trip.days(), trip.ownDays(), trip.quality(),
                trip.theoretical(), trip.minRunningDays()));
    }

    private static boolean callsTwiceInARow(int[] stationIndexes) {
        for (int stop = 1; stop < stationIndexes.length; stop++) {
            if (stationIndexes[stop] == stationIndexes[stop - 1]) return true;
        }
        return false;
    }

    private static List<Call> calls(MergedTrips.Trip trip) {
        byte[] access = trip.access();
        int first = 0;
        int end = trip.stops().size();
        while (first < end && !StopAccess.mayBoard(access, first)) first++;
        while (end > first && !StopAccess.mayAlight(access, end - 1)) end--;
        List<Call> calls = new ArrayList<>();
        for (int stop = first; stop < end; stop++) {
            if (StopAccess.isClosed(access, stop)) continue;
            byte stopAccess = trip.accessAt(stop);
            if (!calls.isEmpty() && trip.stationIndexes()[calls.getLast().from()] == trip.stationIndexes()[stop]) {
                Call before = calls.removeLast();
                calls.add(new Call(before.from(), stop, (byte) (before.access() & stopAccess)));
            } else {
                calls.add(new Call(stop, stop, stopAccess));
            }
        }
        return calls;
    }

    /** The leg from one stop to a later one, over the closed ones between; null where the trip has none at an end. */
    private static Connection leg(Connection[] legs, int from, int to) {
        Connection leaving = legs[from];
        Connection arriving = legs[to - 1];
        if (leaving == null || arriving == null || leaving == arriving) return leaving == arriving ? leaving : null;
        return Connection.builder()
                .tripId(leaving.getTripId())
                .routeName(leaving.getRouteName())
                .fromStopId(leaving.getFromStopId())
                .toStopId(arriving.getToStopId())
                .departureTimeSeconds(leaving.getDepartureTimeSeconds())
                .arrivalTimeSeconds(arriving.getArrivalTimeSeconds())
                .build();
    }
}
