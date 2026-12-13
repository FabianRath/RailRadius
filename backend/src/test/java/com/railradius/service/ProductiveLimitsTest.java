package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class ProductiveLimitsTest {

    // Far above every journey: what a limit without any threshold ahead looks like
    private static final int NO_LIMIT = 1_000_000;
    private static final long MANY_ARRIVALS = 1L << 40;
    private static final int Z2_FASTEST_MINUTES = 100;

    // zeta: ZT1 runs Z1 08:00 -> Z2 09:00 and stops there; from Z2 trips run on to Z3, Z4, Z6 and Z7
    @Test
    void aBoardingMayTakeNoMoreMinutesThanItsTripLeavesToBeatTheFastestCandidateAhead(@TempDir Path dir)
            throws IOException {
        TimetableStore store = TimetableStore.build(GtfsTestFixtures.network(dir, "zeta"));
        int start = station(store, "zeta:Z1");
        ProductiveLimits limits = new ProductiveLimits(store);

        limits.compute(start, store.networkOf(start), candidatesWithZ2Reached(store), 0,
                MANY_ARRIVALS);

        int toZ2 = departureEventTo(store, start, "zeta:Z2");
        assertThat(limits.boardLimit(toZ2)).isEqualTo(Z2_FASTEST_MINUTES - store.boardLegMinutes(toZ2));
        assertThat(limits.boardLimit(departureEventTo(store, start, "zeta:Z9"))).isGreaterThan(NO_LIMIT);
        assertThat(limits.feedLimit(start)).isNegative();
    }

    @Test
    void aBoardingAfterWhichAnotherMayLeadToAnUnreachedStationIsNotLimited(@TempDir Path dir) throws IOException {
        TimetableStore store = TimetableStore.build(GtfsTestFixtures.network(dir, "zeta"));
        int start = station(store, "zeta:Z1");
        ProductiveLimits limits = new ProductiveLimits(store);

        limits.compute(start, store.networkOf(start), candidatesWithZ2Reached(store), 1,
                MANY_ARRIVALS);

        assertThat(limits.boardLimit(departureEventTo(store, start, "zeta:Z2"))).isGreaterThan(NO_LIMIT);
    }

    @Test
    void aRoundTooSmallToPayForThePassesGetsNoLimits(@TempDir Path dir) throws IOException {
        TimetableStore store = TimetableStore.build(GtfsTestFixtures.network(dir, "zeta"));
        int start = station(store, "zeta:Z1");
        ProductiveLimits limits = new ProductiveLimits(store);

        limits.compute(start, store.networkOf(start), candidatesWithZ2Reached(store), 0,
                0);

        assertThat(limits.active()).isFalse();
        assertThat(limits.boardLimit(departureEventTo(store, start, "zeta:Z2"))).isGreaterThan(NO_LIMIT);
    }

    private static StationCandidatesFlat candidatesWithZ2Reached(TimetableStore store) {
        StationCandidatesFlat candidates = new StationCandidatesFlat(store.stations().size());
        candidates.clear();
        LabelArena labels = new LabelArena();
        int z2 = station(store, "zeta:Z2");
        candidates.enter(z2, 0);
        candidates.add(z2, labels.add(0, 0, 1, Z2_FASTEST_MINUTES, LabelArena.NONE, WeekPeriodDays.ALL), labels);
        return candidates;
    }

    /** The event of the station's first departure whose trip stops next at the other one. */
    private static int departureEventTo(TimetableStore store, int station, String nextId) {
        int next = station(store, nextId);
        for (int position = store.departuresStart(station); position < store.departuresEnd(station); position++) {
            int event = store.departureEventAt(position);
            if (store.station(event + 1) == next) return event;
        }
        throw new IllegalStateException("No departure to " + nextId);
    }

    private static int station(TimetableStore store, String id) {
        return store.stations().indexOf(id).orElseThrow();
    }
}
