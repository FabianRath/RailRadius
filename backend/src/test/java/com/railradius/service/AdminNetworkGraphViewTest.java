package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class AdminNetworkGraphViewTest {

    @TempDir
    Path tempDir;

    @Test
    void graphContainsUniqueConnectionsBetweenLocatedStations() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "alpha");

        var view = new AdminNetworkGraphView(graph).get();

        assertThat(view.getStations()).isNotEmpty();
        assertThat(view.getConnections()).isNotEmpty().doesNotHaveDuplicates();
        assertThat(view.getConnections()).allSatisfy(connection -> {
            assertThat(connection.getFrom()).isBetween(0, view.getStations().size() - 1);
            assertThat(connection.getTo()).isBetween(0, view.getStations().size() - 1);
        });
        assertThat(view.getStations()).allSatisfy(station -> {
            assertThat(station.getLatitude()).isFinite();
            assertThat(station.getLongitude()).isFinite();
        });
    }
}
