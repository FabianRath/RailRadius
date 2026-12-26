package com.railradius.service;

import com.railradius.service.MergedTrips.Trip;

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

    // The trips that lose stops or join them
    private final TripColumns shortened = new TripColumns();

    /**
     * The trip without the stops closed to passengers, from the first where one may board to the last where one may
     * leave (before and after those nobody is on the train), and with stops that follow each other at one station
     * joined, as no leg runs from a station to itself and the train would end there. Empty if nobody can ride it.
     */
    Optional<Trip> of(Trip trip) {
        if (isOpen(trip) && !callsTwiceInARow(trip)) return Optional.of(trip);
        List<Call> calls = calls(trip);
        if (calls.size() < 2) return Optional.empty();
        // Nobody leaves at the first stop or boards at the last anyway: said or not, the trips are alike
        calls.set(0, calls.getFirst().withAccess(StopAccess.OPEN));
        calls.set(calls.size() - 1, calls.getLast().withAccess(StopAccess.OPEN));
        int index = shortened.add(trip.tripId(), trip.info(), trip.columns().legRouteName(trip.index(),
                calls.getFirst().to()), trip.vehicleRun(), trip.quality().bits(trip.isTheoretical()), trip.days());
        List<String> legRouteNames = new ArrayList<>(calls.size() - 1);
        for (int i = 0; i < calls.size(); i++) {
            Call call = calls.get(i);
            // A leg runs over the closed stops between, on the line it leaves on
            shortened.addStop(trip.station(call.from()),
                    i == 0 ? TimetableStore.NO_LEG : trip.arrivalSeconds(call.from()),
                    i == calls.size() - 1 ? TimetableStore.NO_LEG : trip.departureSeconds(call.to()), call.access());
            if (i < calls.size() - 1) legRouteNames.add(trip.columns().legRouteName(trip.index(), call.to()));
        }
        if (trip.columns().hasSeveralLines(trip.index())) shortened.setLegRouteNames(index, legRouteNames);
        return Optional.of(trip.withStopsOf(shortened, index));
    }

    private static boolean isOpen(Trip trip) {
        for (int stop = 0; stop < trip.stopCount(); stop++) {
            if (trip.access(stop) != StopAccess.OPEN) return false;
        }
        return true;
    }

    private static boolean callsTwiceInARow(Trip trip) {
        for (int stop = 1; stop < trip.stopCount(); stop++) {
            if (trip.station(stop) == trip.station(stop - 1)) return true;
        }
        return false;
    }

    private static List<Call> calls(Trip trip) {
        int first = 0;
        int end = trip.stopCount();
        while (first < end && !StopAccess.mayBoard(trip.access(first))) first++;
        while (end > first && !StopAccess.mayAlight(trip.access(end - 1))) end--;
        List<Call> calls = new ArrayList<>();
        for (int stop = first; stop < end; stop++) {
            byte access = trip.access(stop);
            if (access == StopAccess.CLOSED) continue;
            if (!calls.isEmpty() && trip.station(calls.getLast().from()) == trip.station(stop)) {
                Call before = calls.removeLast();
                calls.add(new Call(before.from(), stop, (byte) (before.access() & access)));
            } else {
                calls.add(new Call(stop, stop, access));
            }
        }
        return calls;
    }
}
