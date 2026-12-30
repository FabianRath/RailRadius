package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** The columns and the lookup tables beside them, past the size they start with. */
class TripColumnsTest {

    private static final int MANY = 5000;

    @Test
    void packedTripsKeepWhatTheyHaveInTheNewOrderWithTheNewStations() {
        TripColumns columns = new TripColumns();
        for (int trip = 0; trip < MANY; trip++) {
            columns.add("x:Ü" + trip, new TripInfo("N" + trip % 7, null, "Operator"), "R" + trip % 3,
                    trip % 2 == 0 ? "run" + trip : null, DataQuality.EXACT.bits(false, ClockPhase.TOGETHER), ServiceDays.EVERY_DAY);
            for (int stop = 0; stop < 2 + trip % 4; stop++) columns.addStop(stop, trip, trip + 1, StopAccess.OPEN);
        }

        TripColumns packed = columns.packed(new int[] {MANY - 1, 0}, new int[] {5, 4, 3, 2, 1});

        assertThat(packed.tripCount()).isEqualTo(2);
        assertThat(packed.id(0)).isEqualTo("x:Ü" + (MANY - 1));
        assertThat(packed.info(0)).isEqualTo(new TripInfo("N" + (MANY - 1) % 7, null, "Operator"));
        assertThat(packed.vehicleRun(0)).isNull();
        assertThat(packed.vehicleRun(1)).isEqualTo("run0");
        assertThat(packed.days(1)).isSameAs(ServiceDays.EVERY_DAY);
        assertThat(IntStream.range(packed.firstStop(0), packed.endStop(0)).map(packed::station))
                .containsExactly(IntStream.range(0, 2 + (MANY - 1) % 4).map(stop -> 5 - stop).boxed()
                        .toArray(Integer[]::new));
        assertThat(packed.tripOf(packed.firstStop(1))).isEqualTo(1);
        assertThat(packed.isAlike(0, columns, MANY - 1)).as("other stations").isFalse();
    }

    @Test
    void anEdgeKeepsItsNumberHoweverManyFollow() {
        StationEdges edges = new StationEdges();
        for (int i = 0; i < MANY; i++) edges.add(i, 2 * i);

        assertThat(edges.add(17, 34)).isEqualTo(17);
        assertThat(edges.size()).isEqualTo(MANY);
        assertThat(edges.numberOf(MANY - 1, 2 * MANY - 2)).isEqualTo(MANY - 1);
        assertThat(edges.numberOf(1, 1)).isEqualTo(StationEdges.UNKNOWN);
        assertThat(edges.to(17)).isEqualTo(34);
    }

    @Test
    void intsOfAKeyComeInTheOrderTheyWereAdded() {
        IntsByKey ints = new IntsByKey();
        for (int i = 0; i < MANY; i++) ints.add(i % 700, i);

        assertThat(ints.keys()).hasSize(700);
        assertThat(ints.get(3)).startsWith(3, 703, 1403).hasSize(8).isSorted();
        assertThat(ints.get(700)).isEmpty();
        assertThat(ints.contains(700)).isFalse();
    }

    @Test
    void tripsAlikeAreGroupedInTheOrderOfTheirFirst() {
        int[] kinds = {4, 2, 4, 9, 2, 4};
        // All in one hash, so that only the comparison tells them apart
        TripGroups groups = new TripGroups(new int[kinds.length], (trip, other) -> kinds[trip] == kinds[other]);

        assertThat(IntStream.range(0, groups.size()).mapToObj(group -> groups.trips(group).boxed().toList()))
                .containsExactly(List.of(0, 2, 5), List.of(1, 4), List.of(3));
        assertThat(groups.hasOneTrip(2)).isTrue();
    }
}
