package com.railradius.service;

import com.railradius.dto.AdminLandscape;
import com.railradius.dto.AdminLandscape.StationPeak;
import com.railradius.dto.AdminLandscape.TrackStretch;
import com.railradius.service.LandscapeField.Grid;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Against the recording of {@code frontend/js/landscape-field.js} that {@code landscape-parity.test.js} holds. */
class LandscapeFieldTest {

    private static final double TOLERANCE = 1e-6;

    @TempDir
    Path tempDir;

    @Test
    void buildsTheTerrainThePageBuilds() throws IOException {
        JsonNode recording = recording();
        AdminLandscape landscape = new AdminLandscapeView(GtfsTestFixtures.load(tempDir, "kappa", "lambda"),
                GtfsTestFixtures.NO_TRACK_LINES).get();
        assertIsInput(landscape, recording);
        List<TrackStretch> stretches = new ArrayList<>(landscape.getStretches());
        float[][] bent = points(recording.get("bent").get(1));
        stretches.add(new TrackStretch(recording.get("bent").get(0).asDouble(), true, bent));
        List<StationPeak> stations = landscape.getStations();

        Grid grid = LandscapeField.gridAround(stations, stretches, LandscapeField.MAX_CELLS);
        float[] heights = LandscapeField.heights(grid, stations, stretches);
        double coast = grid.column(recording.get("coastLongitude").asDouble());
        boolean[] water = new boolean[heights.length];
        for (int i = 0; i < water.length; i++) water[i] = i % grid.width() >= coast;
        LandscapeField.flattenWater(grid, heights, water, stations);

        assertIsGrid(grid, recording.get("grid"));
        int sampleEvery = recording.get("sampleEvery").asInt();
        for (int i = 0; i < recording.get("samples").size(); i++) {
            assertThat((double) heights[i * sampleEvery]).as("sample %d", i)
                    .isCloseTo(recording.get("samples").get(i).asDouble(), within(TOLERANCE));
        }
        double sum = 0;
        for (float height : heights) sum += height;
        assertThat(sum).isCloseTo(recording.get("sum").asDouble(), within(0.01));
        assertThat(LandscapeField.thinned(bent, grid.cellKm())).hasSize(recording.get("thinned").size());
        assertIsNamedAs(LandscapeField.withAloneKm(stations), recording.get("named"));
    }

    private static void assertIsInput(AdminLandscape landscape, JsonNode recording) {
        assertThat(landscape.getStations()).hasSize(recording.get("stations").size());
        for (int i = 0; i < landscape.getStations().size(); i++) {
            StationPeak station = landscape.getStations().get(i);
            JsonNode row = recording.get("stations").get(i);
            assertThat(station.getId()).isEqualTo(row.get(0).asString());
            assertThat(station.getTrainsPerDay()).isEqualTo(row.get(3).asDouble());
        }
        assertThat(landscape.getStretches()).hasSize(recording.get("stretches").size());
    }

    private static void assertIsGrid(Grid grid, JsonNode recorded) {
        assertThat(grid.width()).isEqualTo(recorded.get("width").asInt());
        assertThat(grid.height()).isEqualTo(recorded.get("height").asInt());
        assertThat(grid.left()).isCloseTo(recorded.get("left").asDouble(), within(1e-12));
        assertThat(grid.top()).isCloseTo(recorded.get("top").asDouble(), within(1e-12));
        assertThat(grid.cell()).isCloseTo(recorded.get("cell").asDouble(), within(1e-15));
        assertThat(grid.cellKm()).isCloseTo(recorded.get("cellKm").asDouble(), within(1e-9));
    }

    private static void assertIsNamedAs(List<LandscapeField.NamedPeak> named, JsonNode recorded) {
        assertThat(named).extracting(peak -> peak.station().getId())
                .containsExactlyElementsOf(recorded.valueStream().map(row -> row.get(0).asString()).toList());
        for (int i = 0; i < named.size(); i++) {
            assertThat(named.get(i).aloneKm()).isCloseTo(recorded.get(i).get(1).asDouble(), within(1e-9));
        }
    }

    private static float[][] points(JsonNode line) {
        float[][] points = new float[line.size()][];
        for (int i = 0; i < points.length; i++) {
            points[i] = new float[] {(float) line.get(i).get(0).asDouble(), (float) line.get(i).get(1).asDouble()};
        }
        return points;
    }

    private static JsonNode recording() throws IOException {
        try (InputStream in = LandscapeFieldTest.class.getResourceAsStream("/landscape-parity.json")) {
            return new ObjectMapper().readTree(in);
        }
    }
}
