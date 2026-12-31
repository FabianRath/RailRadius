package com.railradius.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.railradius.dto.FoundStations;
import com.railradius.model.Station;
import com.railradius.service.CompactResult.PathSummary;
import com.railradius.service.ShownStations.Found;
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
    private final ShownStations shown = new ShownStations("alpha:A1", new JourneyLegBuilder(), NetworkMode.LIVE);

    @BeforeAll
    static void load(@TempDir Path dir) throws Exception {
        served = GtfsTestFixtures.load(dir, "alpha", "beta").served();
    }

    @Test
    void stationsAreGroupedByChangesWithTheirMinutes() {
        assertThat(batches(found("beta:B2", 1, 120), found("alpha:A2", 0, 30), found("alpha:A4", 0, 60)))
                .extracting(FoundStations::getTransfers, FoundStations::getIds, FoundStations::getMinutes)
                .containsExactly(tuple(0, List.of("alpha:A2", "alpha:A4"), List.of(30, 60)),
                        tuple(1, List.of("beta:B2"), List.of(120)));
    }

    @Test
    void howOftenEachStationIsReachedIsSentPerStation() {
        Found daily = found("alpha:A2", new PathSummary(0, 30, false, false, new Frequency(28, 196, 28)));
        Found ending = found("alpha:A4", new PathSummary(0, 60, false, false, new Frequency(5, 10, 5)));

        assertThat(batches(daily, ending)).singleElement().satisfies(batch -> {
            assertThat(batch.getDays()).containsExactly(28, 5);
            assertThat(batch.getDepartures()).containsExactly(196, 10);
            assertThat(batch.getCoveredDays()).containsExactly(28, 5);
        });
        // The usual 28 days go without saying
        assertThat(batches(daily)).singleElement().returns(null, FoundStations::getCoveredDays);
        assertThat(shown.summary(daily).getCoveredDays()).isNull();
        assertThat(shown.summary(ending).getCoveredDays()).isEqualTo(5);
    }

    @Test
    void estimatedAndUntimedPathsAreNamedByTheirPlace() {
        FoundStations batch = batches(found("alpha:A2", 0, 30), found("alpha:A4", path(0, 60, true, false)),
                found("beta:B1", path(0, 90, false, true))).getFirst();

        assertThat(batch.getEstimated()).containsExactly(1);
        assertThat(batch.getUntimed()).containsExactly(2);
    }

    @Test
    void theNetworkReachSendsNoMinutesAndMarksNothingEstimated() {
        ShownStations network = new ShownStations("alpha:A1", new JourneyLegBuilder(), NetworkMode.NETWORK);

        // As a stored result names the path of an estimated train
        FoundStations batch = StationBatches.of(network, REGION,
                List.of(found("alpha:A2", path(0, 0, true, false)))).getFirst();

        assertThat(batch.getMinutes()).isNull();
        assertThat(batch.getEstimated()).isEmpty();
    }

    @Test
    void aStationThePageHasNoLabelForIsSentWhole() {
        Station onUntimedLines = Station.builder().id("osm:2").latitude(48.0).longitude(16.0).build();
        Found notListed = new Found(onUntimedLines, path(0, 0, false, false), false);

        assertThat(batches(found("alpha:A2", 0, 30), notListed)).singleElement().satisfies(batch -> {
            assertThat(batch.getIds()).containsExactly("alpha:A2");
            assertThat(batch.getOthers()).containsExactly(shown.summary(notListed));
        });
    }

    @Test
    void aPageWithoutTheRegionsLabelsGetsEveryStationWhole() {
        Found station = found("alpha:A2", 0, 30);

        for (String labelledRegion : Arrays.asList(null, "europe")) {
            assertThat(StationBatches.of(shown, labelledRegion, List.of(station))).singleElement()
                    .satisfies(batch -> {
                        assertThat(batch.getIds()).isEmpty();
                        assertThat(batch.getOthers()).containsExactly(shown.summary(station));
                    });
        }
    }

    @Test
    void aLongListIsSplitWithoutLosingStations() {
        List<Found> stations = Collections.nCopies(StationBatches.MAX_STATIONS + 1, found("alpha:A2", 0, 30));

        assertThat(StationBatches.of(shown, REGION, stations)).extracting(batch -> batch.getIds().size())
                .containsExactly(StationBatches.MAX_STATIONS, 1);
    }

    @Test
    void whatABatchDoesNotHaveIsLeftOutOfItsJson() {
        assertThat(new JsonMapper().writeValueAsString(batches(found("alpha:A2", 0, 30)).getFirst()))
                .isEqualTo("{\"transfers\":0,\"ids\":[\"alpha:A2\"],\"minutes\":[30]}");
    }

    private List<FoundStations> batches(Found... stations) {
        return StationBatches.of(shown, REGION, List.of(stations));
    }

    private static Found found(String stopId, int transfers, int minutes) {
        return found(stopId, path(transfers, minutes, false, false));
    }

    private static PathSummary path(int transfers, int minutes, boolean estimated, boolean untimed) {
        return new PathSummary(transfers, minutes, estimated, untimed, Frequency.NONE);
    }

    private static Found found(String stopId, PathSummary path) {
        return new Found(served.station(stopId), path, true);
    }
}
