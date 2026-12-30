package com.railradius.service;

import com.railradius.dto.JourneyLeg;
import com.railradius.dto.ReachableStationSummary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The data quality tier (#259) on testamerica, whose AT3 (AM1 → AM3 → AM4) is CONVERTED by its
 * {@code railradius_quality} column. AT1 reaches AM3 faster, so only AM4 is reached through estimated days.
 */
class DataQualityTest {

    private static final TripInfo NO_INFO = new TripInfo(null, null, null);
    private static final int MAX_JOURNEY_MINUTES = 24 * 60;

    @TempDir
    Path tempDir;

    @Test
    void onlyAStationWhosePathRidesAnEstimatedTrainIsEstimatedOnly() throws IOException {
        CompactResult result = searchFromNewYork();

        ShownStations stations = new ShownStations("testamerica:AM1", new JourneyLegBuilder(), NetworkMode.LIVE);
        List<ReachableStationSummary> shown = stations.newInResult(result).stream().map(stations::summary).toList();
        Map<String, Boolean> estimatedOnly = shown.stream()
                .collect(Collectors.toMap(ReachableStationSummary::getStopId,
                        station -> Boolean.TRUE.equals(station.getEstimatedOnly())));

        assertThat(estimatedOnly).containsExactlyInAnyOrderEntriesOf(Map.of(
                "testamerica:AM2", false, "testamerica:AM3", false, "testamerica:AM4", true));
    }

    @Test
    void aLegOnAnEstimatedTrainHasEstimatedDaysAndOthersLeaveItOut() throws IOException {
        CompactResult result = searchFromNewYork();
        JourneyLegBuilder legs = new JourneyLegBuilder();

        assertThat(legs.toReachableStation(result, "testamerica:AM4").orElseThrow().getLegs())
                .extracting(JourneyLeg::getDaysEstimated).containsExactly(true);
        assertThat(legs.toReachableStation(result, "testamerica:AM3").orElseThrow().getLegs())
                .extracting(JourneyLeg::getDaysEstimated).containsOnlyNulls();
    }

    @Test
    void theSameTrainInAnEstimatedAndADatedSourceIsExact() {
        TestNetwork network = new TestNetwork();
        addTrip(network, "x:T1", DataQuality.CONVERTED);
        addTrip(network, "y:T1", DataQuality.EXACT);

        TimetableStore store = network.store(0);

        assertThat(store.tripCount()).isEqualTo(1);
        assertThat(store.quality(0)).isEqualTo(DataQuality.EXACT);
    }

    @Test
    void aFeedListedInTheFileHasItsTierAndAnyOtherIsExact() {
        FeedQualities qualities = new FeedQualities(List.of("hand;MANUAL", "converted; converted"));

        assertThat(qualities.of("hand")).isEqualTo(DataQuality.MANUAL);
        assertThat(qualities.of("converted")).isEqualTo(DataQuality.CONVERTED);
        assertThat(qualities.of("germany")).isEqualTo(DataQuality.EXACT);
        assertThatThrownBy(() -> new FeedQualities(List.of("hand;GUESSED")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theTierFitsTheLowBitsAndTheThirdBitMarksATheoreticalTrip() {
        for (DataQuality quality : DataQuality.values()) {
            assertThat(DataQuality.ofBits(quality.bits(false, ClockPhase.TOGETHER))).isEqualTo(quality);
            assertThat(DataQuality.ofBits(quality.bits(true, ClockPhase.TOGETHER))).isEqualTo(quality);
            assertThat(DataQuality.isTheoretical(quality.bits(false, ClockPhase.TOGETHER))).isFalse();
            assertThat(DataQuality.isTheoretical(quality.bits(true, ClockPhase.TOGETHER))).isTrue();
            for (ClockPhase phase : ClockPhase.values()) {
                byte bits = quality.bits(true, phase);
                assertThat(DataQuality.ofBits(bits)).isEqualTo(quality);
                assertThat(DataQuality.isTheoretical(bits)).isTrue();
                assertThat(DataQuality.phaseBits(bits)).isEqualTo(phase.ordinal());
                assertThat(DataQuality.MANUAL.in(bits)).isEqualTo(DataQuality.MANUAL.bits(true, phase));
            }
        }
    }

    private CompactResult searchFromNewYork() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "testamerica");
        return GtfsTestFixtures.liveResult(graph, "testamerica:AM1", 1);
    }

    private static void addTrip(TestNetwork network, String tripId, DataQuality quality) {
        network.addTrip(tripId, List.of("x:A", "x:B"), NO_INFO, null, quality);
        network.addLeg(tripId, "x:A", "x:B", 100, 200);
    }
}
