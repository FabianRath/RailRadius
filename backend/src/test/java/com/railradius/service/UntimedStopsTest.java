package com.railradius.service;

import org.junit.jupiter.api.Test;

import static com.railradius.service.UntimedStops.NO_TIME;
import static org.assertj.core.api.Assertions.assertThat;

class UntimedStopsTest {

    @Test
    void stopWithOneBlankTimeTakesTheOther() {
        int[] arrivals = {NO_TIME, 600, 1200};
        int[] departures = {0, NO_TIME, 1200};

        UntimedStops.fill(arrivals, departures, new double[] {0, 1000, 1000});

        assertThat(arrivals).containsExactly(0, 600, 1200);
        assertThat(departures).containsExactly(0, 600, 1200);
    }

    @Test
    void untimedStopsWithoutDistancesShareTheRunByStopCount() {
        int[] arrivals = {0, NO_TIME, NO_TIME, 900};
        int[] departures = {0, NO_TIME, NO_TIME, 900};

        UntimedStops.fill(arrivals, departures, new double[4]);

        assertThat(arrivals).containsExactly(0, 300, 600, 900);
        assertThat(departures).containsExactly(0, 300, 600, 900);
    }

    @Test
    void stopsBeforeTheFirstAndAfterTheLastTimedStopStayBlank() {
        int[] arrivals = {NO_TIME, 100, 200, NO_TIME};
        int[] departures = {NO_TIME, 100, 200, NO_TIME};

        UntimedStops.fill(arrivals, departures, new double[] {0, 500, 500, 500});

        assertThat(arrivals).containsExactly(NO_TIME, 100, 200, NO_TIME);
    }
}
