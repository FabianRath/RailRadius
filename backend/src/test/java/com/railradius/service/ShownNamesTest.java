package com.railradius.service;

import com.railradius.dto.JourneyLeg;
import com.railradius.service.SearchRequestValidator.SearchRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** What a visitor reads in a journey after a load, on feeds named like real ones so that their rules apply. */
class ShownNamesTest {

    @TempDir
    Path tempDir;

    @Test
    void aSwedishTrainShowsItsBrandAndNumberAndStationsWithoutTheFeedsWord() throws IOException {
        JourneyLeg leg = leg("sweden", "sweden:S1", "sweden:S2");

        assertThat(leg.getTrainNumber()).isEqualTo("Pendeltåg 43");
        assertThat(leg.getHeadsign()).isEqualTo("Mini Syd");
        assertThat(leg.getFromStation()).isEqualTo("Mini Norr");
        assertThat(leg.getToStation()).isEqualTo("Mini Syd");
    }

    @Test
    void aTrainShowsItsBrandAndOperatorWithoutTheFeedsCodesAndGoesToItsLastStation() throws IOException {
        JourneyLeg leg = leg("france-trsi", "france-trsi:T1", "france-trsi:T2");

        assertThat(leg.getTrainName()).isEqualTo("ZOU!");
        assertThat(leg.getTrainNumber()).isEqualTo("17466");
        assertThat(leg.getOperator()).isEqualTo("Transdev");
        assertThat(leg.getHeadsign()).isEqualTo("Mini Marseille");
    }

    /** The only train between two stations of the feed. */
    private JourneyLeg leg(String feed, String fromId, String toId) throws IOException {
        // load() names a zip by the folder up to its first '-'
        Path zips = Files.createDirectories(tempDir.resolve("gtfs"));
        GtfsTestFixtures.zipFeed(feed, zips.resolve("gtfs_" + feed + ".zip"));
        TransitGraph graph = GtfsTestFixtures.load(tempDir);
        SearchRequest request = new SearchRequest(fromId, 0, 0, 180, null, null, null);
        return GtfsTestFixtures.reachabilityService(graph).journey(GtfsTestFixtures.VISITOR, request, toId)
                .orElseThrow().getLegs().getFirst();
    }
}
