package com.railradius.service;

import com.railradius.service.LandscapeField.Grid;
import com.railradius.service.LandscapeNetwork.Peak;
import com.railradius.service.LandscapeNetwork.Track;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The height field by what it does, and against landscape-recording.json: what it made of gtfs-mini's kappa and lambda
 * plus a bent line when the page still built the terrain itself, which the two did alike.
 */
class LandscapeFieldTest {

    private static final double TOLERANCE = 1e-6;

    @TempDir
    Path tempDir;

    private static final Peak VIENNA = peak("Vienna", 16.4, 48.2, 400);
    private static final Peak LINZ = peak("Linz", 14.3, 48.3, 100);
    private static final Peak GRAZ = peak("Graz", 15.4, 47.1, 100);

    /** A grid with its heights, as the store builds them. */
    private record Field(Grid grid, float[] heights) {

        double at(double longitude, double latitude) {
            double x = grid.column(longitude);
            double y = grid.row(latitude);
            int left = (int) Math.floor(x);
            int top = (int) Math.floor(y);
            if (left < 0 || top < 0 || left >= grid.width() - 1 || top >= grid.height() - 1) return 0;
            int i = top * grid.width() + left;
            double right = x - left;
            double down = y - top;
            return (heights[i] * (1 - right) + heights[i + 1] * right) * (1 - down)
                    + (heights[i + grid.width()] * (1 - right) + heights[i + grid.width() + 1] * right) * down;
        }

        /** Water east of the longitude. */
        boolean[] waterEastOf(double longitude) {
            double coast = grid.column(longitude);
            boolean[] water = new boolean[heights.length];
            for (int i = 0; i < water.length; i++) water[i] = i % grid.width() >= coast;
            return water;
        }
    }

    @Test
    void aPeakIsAsHighAsItsStationAndTheLandBetweenStationsIsFlat() {
        Field field = field(List.of(VIENNA, LINZ, GRAZ));

        // Four times the trains, twice the height
        assertThat(field.at(16.4, 48.2)).isCloseTo(1, within(0.05));
        assertThat(field.at(14.3, 48.3)).isCloseTo(0.5, within(0.05));
        assertThat(field.at(15.35, 48.25)).isZero();
    }

    @Test
    void aRowOfCloseStopsDoesNotPileUpIntoAFalsePeak() {
        List<Peak> stations = new ArrayList<>(List.of(VIENNA));
        for (int i = 0; i < 6; i++) stations.add(peak("Stop " + i, 14.3 + i * 0.01, 48.3, 100));

        assertThat(field(stations).at(14.325, 48.3)).isLessThan(0.65);
    }

    @Test
    void aRidgeFollowsTheBendsOfItsTrackBelowThePeaksAtItsEnds() {
        Field field = field(List.of(VIENNA, LINZ), track(400, 14.3, 48.3, 15.4, 48.6, 16.4, 48.2));

        assertThat(field.at(15.4, 48.6)).isCloseTo(0.75, within(0.05));
        assertThat(field.at(15.35, 48.25)).isZero();
    }

    @Test
    void overlappingStretchesOfOneLineKeepItsHeight() {
        Track stretch = track(100, 14.8, 48.3, 15.6, 48.3);

        double once = field(List.of(VIENNA, LINZ), stretch).at(15.2, 48.3);

        assertThat(field(List.of(VIENNA, LINZ), stretch, stretch).at(15.2, 48.3)).isEqualTo(once);
    }

    @Test
    void theGridLeavesRoomForTheMountainsAtItsEdges() {
        Grid grid = LandscapeField.gridAround(List.of(VIENNA), List.of(), LandscapeField.MAX_CELLS);
        // 27 km, three of the peak's sigmas, on each side of the one station
        assertThat(grid.column(16.4) * grid.cellKm()).isCloseTo(27, within(0.5));
        assertThat((grid.width() - grid.column(16.4)) * grid.cellKm()).isCloseTo(27, within(0.5));
        assertThat(grid.row(48.2) * grid.cellKm()).isCloseTo(27, within(0.5));
    }

    @Test
    void aPeakAtTheCoastKeepsItsHeightOnLandAndLeavesTheSeaFlat() {
        Field field = field(List.of(VIENNA));

        LandscapeField.flattenWater(field.grid(), field.heights(), field.waterEastOf(16.41), List.of(VIENNA));

        assertThat(field.at(16.4, 48.2)).isCloseTo(1, within(0.05));
        assertThat(field.at(16.35, 48.2)).isGreaterThan(0.5);
        assertThat(field.at(16.43, 48.2)).isZero();
        assertThat(field.at(16.5, 48.2)).isZero();
    }

    @Test
    void aStationOnAPierInTheWaterKeepsItsPeak() {
        Field field = field(List.of(VIENNA));
        boolean[] water = new boolean[field.heights().length];
        Arrays.fill(water, true);

        LandscapeField.flattenWater(field.grid(), field.heights(), water, List.of(VIENNA));

        List<Float> standing = new ArrayList<>();
        for (float height : field.heights()) {
            if (height > 0) standing.add(height);
        }
        assertThat(standing).singleElement().satisfies(height -> assertThat(height).isGreaterThan(0.9f));
    }

    @Test
    void awayFromStationsTheLandFallsTowardsTheCoast() {
        Field field = field(List.of(VIENNA, LINZ), track(400, 14.8, 48.3, 15.8, 48.3));
        double before = field.at(15.28, 48.3);

        LandscapeField.flattenWater(field.grid(), field.heights(), field.waterEastOf(15.3), List.of(VIENNA, LINZ));

        assertThat(field.at(15.285, 48.3)).isPositive().isLessThan(before);
        assertThat(field.at(15.299, 48.3)).isZero();
        assertThat(field.at(15.4, 48.3)).isZero();
        assertThat(field.at(15.2, 48.3)).isCloseTo(before, within(0.01));
    }

    @Test
    void aStationStandsAloneUpToTheNearestBusierOne() {
        List<LandscapeField.NamedPeak> named = LandscapeField.withAloneKm(List.of(GRAZ, LINZ, VIENNA));

        assertThat(named).first().extracting(LandscapeField.NamedPeak::aloneKm).isEqualTo(999.0);
        // Linz to Vienna as the crow flies
        assertThat(named).filteredOn(peak -> peak.station() == LINZ)
                .singleElement().satisfies(peak -> assertThat(peak.aloneKm()).isCloseTo(156, within(1.0)));
    }

    @Test
    void aThinnedLineKeepsItsEndsAndPointsFarEnoughApart() {
        float[][] line = {{14, 48}, {14.001f, 48}, {14.02f, 48}, {14.021f, 48}, {14.022f, 48}};

        assertThat(LandscapeField.thinned(line, 1)).containsExactly(line[0], line[2], line[4]);
    }

    @Test
    void buildsTheRecordedTerrain() throws IOException {
        JsonNode recording = recording();
        LandscapeNetwork network = GtfsTestFixtures.landscapeNetwork(
                GtfsTestFixtures.load(tempDir, "kappa", "lambda"));
        assertIsInput(network, recording);
        List<Track> stretches = new ArrayList<>(network.stretches());
        float[][] bent = points(recording.get("bent").get(1));
        stretches.add(new Track(recording.get("bent").get(0).asDouble(), bent));
        List<Peak> stations = network.stations();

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

    private static Peak peak(String name, double longitude, double latitude, double trainsPerDay) {
        return new Peak(name, name, latitude, longitude, trainsPerDay);
    }

    /** lonLat: longitude and latitude in turn. */
    private static Track track(double trainsPerDay, double... lonLat) {
        float[][] points = new float[lonLat.length / 2][];
        for (int i = 0; i < points.length; i++) {
            points[i] = new float[] {(float) lonLat[2 * i], (float) lonLat[2 * i + 1]};
        }
        return new Track(trainsPerDay, points);
    }

    private static Field field(List<Peak> stations, Track... tracks) {
        Grid grid = LandscapeField.gridAround(stations, List.of(tracks), LandscapeField.MAX_CELLS);
        return new Field(grid, LandscapeField.heights(grid, stations, List.of(tracks)));
    }

    private static void assertIsInput(LandscapeNetwork network, JsonNode recording) {
        assertThat(network.stations()).hasSize(recording.get("stations").size());
        for (int i = 0; i < network.stations().size(); i++) {
            Peak station = network.stations().get(i);
            JsonNode row = recording.get("stations").get(i);
            assertThat(station.id()).isEqualTo(row.get(0).asString());
            assertThat(station.trainsPerDay()).isEqualTo(row.get(3).asDouble());
        }
        assertThat(network.stretches()).hasSize(recording.get("stretches").size());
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
        assertThat(named).extracting(peak -> peak.station().id())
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
        try (InputStream in = LandscapeFieldTest.class.getResourceAsStream("/landscape-recording.json")) {
            return new ObjectMapper().readTree(in);
        }
    }
}
