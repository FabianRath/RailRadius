package com.railradius.service;

import com.railradius.dto.AdminLandscape;
import com.railradius.dto.AdminLandscape.StationPeak;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class AdminLandscapeViewTest {

    @TempDir
    Path tempDir;

    @Test
    void holdsTheStationsOfEuropeOnly() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "kappa", "testjapan");

        AdminLandscape landscape = new AdminLandscapeView(graph, GtfsTestFixtures.NO_TRACK_LINES).get();

        assertThat(landscape.getStations()).hasSize(10).extracting(StationPeak::getId)
                .allMatch(id -> id.startsWith("kappa:"));
        assertThat(landscape.getStretches()).hasSize(6);
    }

    @Test
    void isKeptUntilAnotherGraphIsServed() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "kappa");
        AdminLandscapeView view = new AdminLandscapeView(graph, GtfsTestFixtures.NO_TRACK_LINES);

        AdminLandscape landscape = view.get();

        assertThat(view.get()).isSameAs(landscape);
        graph.serve(GtfsTestFixtures.network(tempDir, "epsilon").servedData(graph.todayEpochDay()));
        assertThat(view.get().getStations()).extracting(StationPeak::getId).contains("epsilon:E1");
    }
}
