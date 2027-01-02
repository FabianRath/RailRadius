package com.railradius.service;

import com.railradius.model.Station;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static com.railradius.service.UntimedStops.NO_TIME;
import static org.assertj.core.api.Assertions.assertThat;

class TripStopTimesTest {

    private static final Station A = at(16.00), C = at(16.05), B = at(16.10), NOWHERE = null;

    @Test
    void aStopWithoutAPlaceDoesNotGiveItsNeighbourTheTimeOfTheNextTimedStop() {
        assertThat(filled(new Station[] {A, C, NOWHERE, B}, 0, NO_TIME, NO_TIME, 3600)[1]).isEqualTo(1800);
        assertThat(filled(new Station[] {A, NOWHERE, C, B}, 0, NO_TIME, NO_TIME, 3600)[2]).isEqualTo(1800);
    }

    @Test
    void aTimedStopWithoutAPlaceLeavesTheStopsBesideItSharedByCount() {
        assertThat(filled(new Station[] {A, C, NOWHERE}, 0, NO_TIME, 3600)[1]).isEqualTo(1800);
        assertThat(filled(new Station[] {NOWHERE, C, B}, 0, NO_TIME, 3600)[1]).isEqualTo(1800);
    }

    /** The times of the stops that are kept, by their place in the trip. */
    private static int[] filled(Station[] stations, int... seconds) {
        TripStopTimes times = new TripStopTimes();
        times.count = stations.length;
        times.stop = new TripStopTimes.Stop[stations.length];
        for (int i = 0; i < stations.length; i++) {
            times.stop[i] = new TripStopTimes.Stop("S" + i, stations[i], i, false, null, null, null, false);
        }
        times.arrivals = seconds.clone();
        times.departures = seconds.clone();
        times.access = new byte[stations.length];
        times.fillUntimedStops();
        return Arrays.copyOf(times.arrivals, times.count);
    }

    private static Station at(double longitude) {
        return Station.builder().latitude(48.0).longitude(longitude).build();
    }
}
