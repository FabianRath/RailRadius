package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.Coordinates;
import lombok.extern.slf4j.Slf4j;

import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Trips of a few days with a wrong time in their feed: faster than any train on a hop that others of the feed cover in
 * a possible time. Eurostar's 9434 of 1 January reaches Paris an hour early, 11 minutes after Brussels, and as the
 * fastest it would be the one shown. Where the trips with that wrong time run on more days together they stay: without
 * Amtrak's 4, wrong between two stops every day, Los Angeles-Chicago would have no train. Where all are too fast, a
 * stop is in the wrong place ({@link StationSanity}).
 */
@Slf4j
final class WrongTimes {

    private record Ride(int edge, int seconds) {}

    private final TripColumns trips;
    private final StationEdges edges;
    private final double[] metersByEdge;
    // Edges some trips cover too fast and others in a possible time
    private final BitSet doubtful;

    private WrongTimes(TripColumns trips, List<Station> stations, StationEdges edges) {
        this.trips = trips;
        this.edges = edges;
        metersByEdge = new double[edges.size()];
        for (int edge = 0; edge < metersByEdge.length; edge++) {
            Station from = stations.get(edges.from(edge));
            Station to = stations.get(edges.to(edge));
            metersByEdge[edge] = Coordinates.distanceMeters(from.getLatitude(), from.getLongitude(), to.getLatitude(),
                    to.getLongitude());
        }
        BitSet tooFast = new BitSet();
        doubtful = new BitSet();
        for (int trip = 0; trip < trips.tripCount(); trip++) {
            forEachLeg(trip, (edge, seconds) -> (isTooFast(edge, seconds) ? tooFast : doubtful).set(edge));
        }
        doubtful.and(tooFast);
    }

    private interface LegConsumer {
        void accept(int edge, int seconds);
    }

    /** The feed's trips with such a time; stations by their number in the trips. */
    static BitSet trips(TripColumns trips, List<Station> stations, StationEdges edges) {
        BitSet wrong = new WrongTimes(trips, stations, edges).wrongTrips();
        if (!wrong.isEmpty()) {
            log.warn("  Dropped {} trips with a wrong time: faster than any train where others are not",
                    wrong.cardinality());
        }
        return wrong;
    }

    private BitSet wrongTrips() {
        BitSet wrong = new BitSet();
        if (doubtful.isEmpty()) return wrong;
        // A daily train can be several trips, by period or by a clock change, all with the same wrong time
        Map<Ride, ServiceDays> daysByRide = new HashMap<>();
        for (int trip = 0; trip < trips.tripCount(); trip++) {
            ServiceDays days = trips.days(trip);
            forEachWrongRide(trip, ride -> daysByRide.merge(ride, days, ServiceDays::union));
        }
        for (int trip = 0; trip < trips.tripCount(); trip++) {
            int current = trip;
            forEachWrongRide(trip, ride -> {
                if (isRare(daysByRide.get(ride))) wrong.set(current);
            });
        }
        return wrong;
    }

    private void forEachWrongRide(int trip, Consumer<Ride> action) {
        forEachLeg(trip, (edge, seconds) -> {
            if (doubtful.get(edge) && isTooFast(edge, seconds)) action.accept(new Ride(edge, seconds));
        });
    }

    private void forEachLeg(int trip, LegConsumer action) {
        for (int stop = trips.firstStop(trip) + 1; stop < trips.endStop(trip); stop++) {
            action.accept(edges.numberOf(trips.station(stop - 1), trips.station(stop)),
                    trips.arrivalSeconds(stop) - trips.departureSeconds(stop - 1));
        }
    }

    private boolean isTooFast(int edge, int seconds) {
        return StationSanity.fasterThanAnyTrain(metersByEdge[edge], seconds);
    }

    private static boolean isRare(ServiceDays days) {
        return days != ServiceDays.EVERY_DAY && days.dayCount() < RareTrainFilter.MIN_RUNNING_DAYS;
    }
}
