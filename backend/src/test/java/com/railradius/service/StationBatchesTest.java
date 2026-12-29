package com.railradius.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.railradius.dto.FoundStations;
import com.railradius.dto.ReachableStationSummary;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class StationBatchesTest {

    private static final String REGION = NetworkRegions.OTHER;

    // Loaded once: the tests only read it
    private static ServedGraph served;

    @BeforeAll
    static void load(@TempDir Path dir) throws Exception {
        served = GtfsTestFixtures.load(dir, "alpha", "beta").served();
    }

    @Test
    void stationsAreGroupedByChangesWithTheirMinutes() {
        assertThat(batches(found("beta:B2", 1).totalDurationMinutes(120).build(),
                found("alpha:A2", 0).totalDurationMinutes(30).build(),
                found("alpha:A4", 0).totalDurationMinutes(60).build()))
                .extracting(FoundStations::getTransfers, FoundStations::getIds, FoundStations::getMinutes)
                .containsExactly(tuple(0, List.of("alpha:A2", "alpha:A4"), List.of(30, 60)),
                        tuple(1, List.of("beta:B2"), List.of(120)));
    }

    @Test
    void estimatedAndUntimedPathsAreNamedByTheirPlace() {
        FoundStations batch = batches(found("alpha:A2", 0).build(), found("alpha:A4", 0).estimatedOnly(true).build(),
                found("beta:B1", 0).untimed(true).build()).getFirst();

        assertThat(batch.getEstimated()).containsExactly(1);
        assertThat(batch.getUntimed()).containsExactly(2);
    }

    @Test
    void aStationThePageHasNoLabelForIsSentWhole() {
        ReachableStationSummary known = found("alpha:A2", 0).build();
        ReachableStationSummary onlyOnUntimedLines = found("osm:2", 0).build();

        assertThat(batches(known, onlyOnUntimedLines)).singleElement().satisfies(batch -> {
            assertThat(batch.getIds()).containsExactly("alpha:A2");
            assertThat(batch.getOthers()).containsExactly(onlyOnUntimedLines);
        });
    }

    @Test
    void aPageWithoutTheRegionsLabelsGetsEveryStationWhole() {
        ReachableStationSummary station = found("alpha:A2", 0).build();

        for (String labelledRegion : Arrays.asList(null, "europe")) {
            assertThat(StationBatches.of(served, labelledRegion, List.of(station))).singleElement()
                    .satisfies(batch -> {
                        assertThat(batch.getIds()).isEmpty();
                        assertThat(batch.getOthers()).containsExactly(station);
                    });
        }
    }

    @Test
    void aLongListIsSplitWithoutLosingStations() {
        List<ReachableStationSummary> stations =
                Collections.nCopies(StationBatches.MAX_STATIONS + 1, found("alpha:A2", 0).build());

        assertThat(StationBatches.of(served, REGION, stations)).extracting(batch -> batch.getIds().size())
                .containsExactly(StationBatches.MAX_STATIONS, 1);
    }

    @Test
    void whatABatchDoesNotHaveIsLeftOutOfItsJson() {
        assertThat(new JsonMapper().writeValueAsString(batches(found("alpha:A2", 0).build()).getFirst()))
                .isEqualTo("{\"transfers\":0,\"ids\":[\"alpha:A2\"]}");
    }

    private List<FoundStations> batches(ReachableStationSummary... stations) {
        return StationBatches.of(served, REGION, List.of(stations));
    }

    private static ReachableStationSummary.ReachableStationSummaryBuilder found(String stopId, int transfers) {
        return ReachableStationSummary.builder().stopId(stopId).transfers(transfers);
    }
}
