package com.railradius.service;

import com.railradius.service.RailTripReader.RailRoute;
import com.railradius.service.RailTripReader.RailTrip;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PlaceholderTripsTest {

    // The tests' placeholder-trips.txt names trips of testthai by their agency
    @Test
    void aRouteWithoutAnAgencyKeepsItsTrips() {
        Map<String, RailTrip> trips = new HashMap<>(Map.of("T1", new RailTrip("R1", "S", null, null, null, null)));
        Map<String, RailRoute> routes = Map.of("R1", new RailRoute("R9", null, null, null, null, null));

        new PlaceholderTrips().dropFrom(trips, routes, "testthai");

        assertThat(trips).containsKey("T1");
    }
}
