package com.railradius.service;

import com.railradius.service.DailyTrains.IndexPair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class DailyTrainsTest {

    private static final int TODAY = (int) GtfsTestFixtures.TODAY.toEpochDay();

    @TempDir
    Path tempDir;

    @Test
    void aTrainCountsAsItsShareOfTheDaysItsFeedRuns() throws IOException {
        ServedGraph served = GtfsTestFixtures.load(tempDir, "zeta").served();
        TimetableStore store = served.store();

        DailyTrains trains = DailyTrains.of(store, served.feeds(), TODAY);

        assertThat(between(store, trains, "zeta:Z2", "zeta:Z7")).as("daily").isEqualTo(1);
        assertThat(between(store, trains, "zeta:Z2", "zeta:Z5")).as("Saturdays").isCloseTo(1.0 / 7, within(1e-9));
        assertThat(trains.atStation()[index(store, "zeta:Z5")]).isCloseTo(1.0 / 7, within(1e-9));
    }

    @Test
    void daysAfterTheFeedsLastOneDoNotCount() throws IOException {
        TimetableStore store = GtfsTestFixtures.load(tempDir, "zeta").served().store();
        // As if the later days came from trains zeta shares with a feed that runs longer
        FeedValidity fiveWeeks = new FeedValidity(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 2, 8));

        DailyTrains trains = DailyTrains.of(store,
                List.of(new FeedTimespan("zeta", fiveWeeks, List.of(), List.of())), TODAY);

        assertThat(between(store, trains, "zeta:Z2", "zeta:Z7")).as("daily").isEqualTo(1);
        assertThat(between(store, trains, "zeta:Z1", "zeta:Z10")).as("daily from 2 February on")
                .isCloseTo(1.0 / 5, within(1e-9));
    }

    @Test
    void trainsBothWaysAddUp() throws IOException {
        ServedGraph served = GtfsTestFixtures.load(tempDir, "kappa").served();
        TimetableStore store = served.store();

        DailyTrains trains = DailyTrains.of(store, served.feeds(), TODAY);

        assertThat(between(store, trains, "kappa:K8", "kappa:K9")).as("one train each way, no calendar").isEqualTo(2);
        assertThat(trains.atStation()[index(store, "kappa:K8")]).isEqualTo(2);
    }

    @Test
    void trainsOfAnExpiredFeedDoNotCount() throws IOException {
        ServedGraph served = GtfsTestFixtures.load(tempDir, "beta", "mu").served();
        TimetableStore store = served.store();

        DailyTrains trains = DailyTrains.of(store, served.feeds(), TODAY);

        assertThat(trains.atStation()[index(store, "mu:M2")]).isZero();
        assertThat(trains.between()).doesNotContainKey(pair(store, "mu:M2", "mu:M3"));
        assertThat(trains.atStation()[index(store, "beta:B1")]).isEqualTo(3);
    }

    private static double between(TimetableStore store, DailyTrains trains, String stopId, String otherId) {
        return trains.between().get(pair(store, stopId, otherId));
    }

    private static IndexPair pair(TimetableStore store, String stopId, String otherId) {
        return IndexPair.of(index(store, stopId), index(store, otherId));
    }

    private static int index(TimetableStore store, String stopId) {
        return store.stations().indexOf(stopId).orElseThrow();
    }
}
