package com.railradius.service;

import com.railradius.service.LandscapeNetwork.Peak;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class LandscapeNetworkTest {

    @TempDir
    Path tempDir;

    @Test
    void holdsTheStationsOfEuropeOnly() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "kappa", "testjapan");

        LandscapeNetwork network = GtfsTestFixtures.landscapeNetwork(graph);

        assertThat(network.stations()).hasSize(10).extracting(Peak::id).allMatch(id -> id.startsWith("kappa:"));
        assertThat(network.stretches()).hasSize(6);
    }
}
