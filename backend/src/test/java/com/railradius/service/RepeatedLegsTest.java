package com.railradius.service;

import com.railradius.model.Connection;
import com.railradius.model.Station;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Which times a trip has that runs one edge twice, before and after its stations were merged. */
class RepeatedLegsTest {

    private static final TripInfo NO_INFO = new TripInfo(null, null, null);
    private static final int STATIONS = 60;

    @Test
    void aTripRoundALoopHasTheTimesOfItsLastRound() throws IOException {
        // Too far apart to merge: a load without a single merge settles the times too
        TestNetwork network = TestNetwork.of(
                Station.builder().id("x:A").name("x:A").latitude(46.0).longitude(14.0).build(),
                Station.builder().id("x:B").name("x:B").latitude(47.0).longitude(15.0).build());
        List<Connection> legs = addTrip(network, "x:T", List.of("x:A", "x:B", "x:A", "x:B"));

        new StationDeduplicator(GtfsTestFixtures.countryLocator()).deduplicate(network.built());
        network.store(0);

        assertThat(departures(network.built(), "x:T")).containsExactly(legs.get(2).getDepartureTimeSeconds(),
                legs.get(1).getDepartureTimeSeconds(), legs.get(2).getDepartureTimeSeconds());
    }

    // The store once kept every leg in a map by edge, and a merge moved the lists there: this is that code
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8})
    void mergedStationsLeaveTheLegThatTheMapByEdgeListedLast(int seed) {
        Random random = new Random(seed);
        TestNetwork network = new TestNetwork();
        Map<String, List<Connection>> legsByEdge = new ConcurrentHashMap<>();
        Map<String, List<String>> tripStops = new HashMap<>();
        for (int trip = 0; trip < 200; trip++) {
            // Few stations each, so that trips pass the same ones again
            int first = random.nextInt(STATIONS);
            List<String> stops = IntStream.range(0, 12).mapToObj(i -> stop(first + random.nextInt(8))).toList();
            tripStops.put("x:T" + trip, stops);
            for (Connection leg : addTrip(network, "x:T" + trip, stops)) {
                legsByEdge.computeIfAbsent(leg.getFromStopId() + "->" + leg.getToStopId(), k -> new ArrayList<>())
                        .add(leg);
            }
        }
        Map<String, String> aliases = new HashMap<>();
        for (int station = 1; station < STATIONS; station++) {
            if (random.nextInt(3) == 0) aliases.put(stop(station), stop(random.nextInt(station)));
        }
        Map<String, String> canonical = new HashMap<>(aliases.size() * 2);
        aliases.keySet().forEach(alias -> canonical.put(alias, RailNetwork.canonicalOf(alias, aliases)));

        network.built().mergeStations(aliases);
        canonical.keySet().forEach(alias -> moveLegs(legsByEdge, alias, canonical));

        tripStops.forEach((tripId, stops) -> {
            List<String> merged = stops.stream().map(stop -> canonical.getOrDefault(stop, stop)).toList();
            assertThat(TestNetwork.stopsOnTrip(network.built(), tripId)).isEqualTo(merged);
            assertThat(departures(network.built(), tripId)).isEqualTo(IntStream.range(0, merged.size() - 1)
                    .mapToObj(leg -> legsByEdge.get(merged.get(leg) + "->" + merged.get(leg + 1)).stream()
                            .filter(c -> c.getTripId().equals(tripId)).toList().getLast().getDepartureTimeSeconds())
                    .toList());
        });
    }

    private static void moveLegs(Map<String, List<Connection>> legsByEdge, String alias,
                                 Map<String, String> canonical) {
        List<String> moved = legsByEdge.keySet().stream()
                .filter(key -> key.startsWith(alias + "->") || key.endsWith("->" + alias)).toList();
        for (String key : moved) {
            List<Connection> legs = legsByEdge.remove(key);
            String[] ends = key.split("->");
            String newKey = canonical.getOrDefault(ends[0], ends[0]) + "->" + canonical.getOrDefault(ends[1], ends[1]);
            legsByEdge.computeIfAbsent(newKey, k -> new ArrayList<>()).addAll(legs);
        }
    }

    private static String stop(int station) {
        return "x:" + station % STATIONS;
    }

    /** A trip that leaves a stop every 10 minutes and takes 5 to the next. */
    private static List<Connection> addTrip(TestNetwork network, String tripId, List<String> stops) {
        stops.forEach(id -> network.addStationIfAbsent(Station.builder().id(id).name(id).build()));
        network.addTrip(tripId, stops, NO_INFO, null, DataQuality.EXACT);
        List<Connection> legs = IntStream.range(0, stops.size() - 1).mapToObj(leg -> Connection.builder().tripId(tripId)
                .routeName("R").fromStopId(stops.get(leg)).toStopId(stops.get(leg + 1))
                .departureTimeSeconds(600 * leg).arrivalTimeSeconds(600 * leg + 300).build()).toList();
        legs.forEach(network::addConnection);
        return legs;
    }

    private static List<Integer> departures(RailNetwork network, String tripId) {
        MergedTrips.Trip trip = TestNetwork.trips(network).filter(t -> t.tripId().equals(tripId)).findFirst()
                .orElseThrow();
        return IntStream.range(0, trip.stopCount() - 1).mapToObj(trip::departureSeconds).toList();
    }
}
