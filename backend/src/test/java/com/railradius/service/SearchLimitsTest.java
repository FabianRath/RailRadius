package com.railradius.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.railradius.model.Connection;
import com.railradius.model.Station;
import com.railradius.service.MergedTrips.Trip;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Holds the data build's limits for a trip to what the engine really takes. */
class SearchLimitsTest {

    private static final int TODAY = (int) GtfsTestFixtures.TODAY.toEpochDay();
    private static final int MINUTE = 60;
    private static final int DAY = 24 * 60 * MINUTE;
    private static final int LAST_MINUTE = SearchLimits.MAX_MINUTE * MINUTE + MINUTE - 1;
    // Twice as many as the engine's lists can number
    private static final int TOO_MANY_DAY_PATTERNS = 1 << 17;

    private final SearchLimits limits = GtfsTestFixtures.searchLimits();

    static Stream<Trip> tripsAtTheLimit() {
        return Stream.of(everyMinute(SearchLimits.MAX_STOPS), trip(0, LAST_MINUTE),
                // Back to midnight each night, five times
                trip(DAY - MINUTE, 0, DAY - MINUTE, 0, DAY - MINUTE, 0, DAY - MINUTE, 0, DAY - MINUTE, 0));
    }

    static Stream<Trip> tripsBeyondIt() {
        // 32,767 minutes are the engine's own limit for the clock set back again and again
        int[] nights = IntStream.range(0, 50).map(time -> time % 2 == 0 ? DAY - MINUTE : 0).toArray();
        return Stream.of(everyMinute(SearchLimits.MAX_STOPS + 1), trip(0, LAST_MINUTE + 1), trip(-DAY, 0),
                trip(nights));
    }

    @ParameterizedTest
    @MethodSource("tripsAtTheLimit")
    void theEngineTakesATripAtTheLimit(Trip trip) {
        assertThat(SearchLimits.problemOf(trip)).isEmpty();
        assertThatCode(() -> limits.check(store(List.of(trip)), TODAY)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @MethodSource("tripsBeyondIt")
    void aTripBeyondItWouldStopEverySearch(Trip trip) {
        assertThat(SearchLimits.problemOf(trip)).isPresent();
        assertThatThrownBy(() -> limits.check(store(List.of(everyMinute(2), trip)), TODAY))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("can't take the new store");
    }

    @Test
    void aTripTheEngineCantTakeIsLeftOutAndTheOthersAreSearched() {
        RailNetwork network = new RailNetwork();
        add(network, "x:long", everyMinute(SearchLimits.MAX_STOPS + 1));
        add(network, "x:short", everyMinute(3));

        TimetableStore store = TimetableStore.build(network, TODAY);

        assertThat(store.tripCount()).isEqualTo(1);
        assertThat(store.tripId(0)).isEqualTo("x:short");
        assertThat(network.leftOutTrips()).containsExactly("x:long from Stop 0 to Stop 127: 128 stops, at most 127");
        assertThatCode(() -> limits.check(store, TODAY)).doesNotThrowAnyException();
    }

    @Test
    void aStoreWithTooManyDifferentDaysIsRefused() {
        List<Trip> trips = IntStream.range(1, TOO_MANY_DAY_PATTERNS).mapToObj(pattern -> {
            BitSet days = BitSet.valueOf(new long[] {pattern});
            Trip trip = everyMinute(2);
            return new Trip("x:" + pattern, trip.stops(), trip.stationIndexes(), trip.access(), trip.legConnections(),
                    ServiceDays.of(days, TODAY), ServiceDays.of(days, TODAY), DataQuality.EXACT, false, 0);
        }).toList();

        assertThatThrownBy(() -> limits.check(store(trips), TODAY)).isInstanceOf(IllegalStateException.class);
    }

    /** Past every rule for single trips, as the store would be without them. */
    private static TimetableStore store(List<Trip> trips) {
        Map<String, Integer> stationIndexes = new HashMap<>();
        trips.forEach(trip -> {
            for (int stop = 0; stop < trip.stops().size(); stop++) {
                stationIndexes.put(trip.stops().get(stop), trip.stationIndexes()[stop]);
            }
        });
        return TimetableStore.of(new MergedTrips(trips, stationIndexes, trips.size()));
    }

    private static void add(RailNetwork network, String tripId, Trip trip) {
        trip.stops().forEach(id -> network.addStationIfAbsent(Station.builder().id(id)
                .name("Stop " + id.substring(2)).latitude(0.0).longitude(Double.parseDouble(id.substring(2)) / 10)
                .build()));
        network.addTrip(tripId, trip.stops(), new TripInfo(null, null, null), null, DataQuality.EXACT);
        for (Connection leg : trip.legConnections()) {
            leg.setTripId(tripId);
            network.addConnection(leg);
        }
    }

    /** A stop a minute, standing nowhere. */
    private static Trip everyMinute(int stops) {
        return trip(IntStream.range(0, stops).map(stop -> stop * MINUTE).toArray());
    }

    /** A trip that leaves its stops 0, 1, 2, … at these seconds, as soon as it has come there. */
    private static Trip trip(int... seconds) {
        List<String> stops = IntStream.range(0, seconds.length).mapToObj(stop -> "x:" + stop).toList();
        List<Connection> legs = new ArrayList<>();
        for (int leg = 0; leg + 1 < seconds.length; leg++) {
            legs.add(Connection.builder().tripId("x:trip").routeName("R").fromStopId(stops.get(leg))
                    .toStopId(stops.get(leg + 1)).departureTimeSeconds(seconds[leg])
                    .arrivalTimeSeconds(seconds[leg + 1]).build());
        }
        return new Trip("x:trip", stops, IntStream.range(0, seconds.length).toArray(), StopAccess.ALL_OPEN,
                legs.toArray(Connection[]::new), ServiceDays.EVERY_DAY, ServiceDays.EVERY_DAY, DataQuality.EXACT,
                false, 0);
    }
}
