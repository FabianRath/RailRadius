package com.railradius.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.railradius.model.Connection;
import com.railradius.model.Station;
import com.railradius.service.MergedTrips.Trip;
import java.util.BitSet;
import java.util.List;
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
        TestNetwork network = new TestNetwork();
        add(network, "x:long", everyMinute(SearchLimits.MAX_STOPS + 1));
        add(network, "x:short", everyMinute(3));

        TimetableStore store = network.store(TODAY);

        assertThat(store.tripCount()).isEqualTo(1);
        assertThat(store.tripId(0)).isEqualTo("x:short");
        assertThat(network.built().leftOutTrips())
                .containsExactly("x:long from Stop 0 to Stop 127: 128 stops, at most 127");
        assertThatCode(() -> limits.check(store, TODAY)).doesNotThrowAnyException();
    }

    @Test
    void aStoreWithTooManyDifferentDaysIsRefused() {
        Trip daily = everyMinute(2);
        List<Trip> trips = IntStream.range(1, TOO_MANY_DAY_PATTERNS).mapToObj(pattern -> {
            BitSet days = BitSet.valueOf(new long[] {pattern});
            return daily.withDays(ServiceDays.of(days, TODAY), ServiceDays.of(days, TODAY));
        }).toList();

        assertThatThrownBy(() -> limits.check(store(trips), TODAY)).isInstanceOf(IllegalStateException.class);
    }

    /** Past every rule for single trips, as the store would be without them. */
    private static TimetableStore store(List<Trip> trips) {
        int stationCount = trips.stream().mapToInt(Trip::stopCount).max().orElseThrow();
        return TimetableStore.of(new MergedTrips(trips, IntStream.range(0, stationCount).toArray(),
                IntStream.range(0, stationCount).mapToObj(station -> "x:" + station).toList()));
    }

    private static void add(TestNetwork network, String tripId, Trip trip) {
        List<String> stops = IntStream.range(0, trip.stopCount()).mapToObj(stop -> "x:" + stop).toList();
        for (int stop = 0; stop < stops.size(); stop++) {
            network.addStationIfAbsent(Station.builder().id(stops.get(stop)).name("Stop " + stop).latitude(0.0)
                    .longitude(stop / 10.0).build());
        }
        network.addTrip(tripId, stops, new TripInfo(null, null, null), null, DataQuality.EXACT);
        for (int leg = 0; leg + 1 < stops.size(); leg++) {
            network.addConnection(Connection.builder().tripId(tripId).routeName("R").fromStopId(stops.get(leg))
                    .toStopId(stops.get(leg + 1)).departureTimeSeconds(trip.departureSeconds(leg))
                    .arrivalTimeSeconds(trip.arrivalSeconds(leg + 1)).build());
        }
    }

    /** A stop a minute, standing nowhere. */
    private static Trip everyMinute(int stops) {
        return trip(IntStream.range(0, stops).map(stop -> stop * MINUTE).toArray());
    }

    /** A trip that leaves its stops 0, 1, 2, … at these seconds, as soon as it has come there. */
    private static Trip trip(int... seconds) {
        TripColumns columns = new TripColumns();
        columns.add("x:trip", new TripInfo(null, null, null), "R", null, DataQuality.EXACT.bits(false),
                ServiceDays.EVERY_DAY);
        for (int stop = 0; stop < seconds.length; stop++) {
            columns.addStop(stop, stop == 0 ? TimetableStore.NO_LEG : seconds[stop],
                    stop == seconds.length - 1 ? TimetableStore.NO_LEG : seconds[stop], StopAccess.OPEN);
        }
        return new Trip(columns, 0, 0);
    }
}
