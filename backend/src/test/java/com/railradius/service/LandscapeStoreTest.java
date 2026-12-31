package com.railradius.service;

import com.railradius.dto.AdminLandscape;
import com.railradius.dto.LandscapeFileInfo;
import com.railradius.dto.LandscapeInfo;
import com.railradius.service.LandscapeField.Grid;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class LandscapeStoreTest {

    @TempDir
    Path tempDir;

    /** A heights file as a page decodes it. */
    private record Decoded(int width, int height, double left, double top, double cell, double busiest,
                           float[] heights) {}

    @Test
    void publishesTheStationsAndTheHeightsInTwoSizesUnderTheirVersions() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "kappa");
        LandscapeStore store = GtfsTestFixtures.landscapeStore(tempDir, graph);
        assertThat(store.current()).isEmpty();

        store.buildServed();

        LandscapeInfo info = store.current().orElseThrow();
        for (LandscapeFileInfo file : List.of(info.getCoarse(), info.getFull(), info.getStations())) {
            assertThat(file.getVersion()).matches("[0-9a-f]{16}");
            assertThat(file.getPath()).startsWith("/api/landscape/" + file.getVersion() + ".");
        }
        Path stationsFile = store.stations(info.getStations().getVersion()).orElseThrow();
        assertThat(info.getStations().getSizeBytes()).isEqualTo(Files.size(stationsFile));
        JsonNode json = new ObjectMapper().readTree(unzipped(stationsFile));
        assertThat(json.get("stations")).hasSize(10);
        assertThat(json.get("stretches")).hasSize(6);
        // Busiest first: id, name, longitude, latitude, trains a day, km to the nearest busier one
        assertThat(json.get("stations").get(0).size()).isEqualTo(6);
        assertThat(json.get("stations").get(0).get(5).asDouble()).isEqualTo(999);
        assertThat(json.get("stretches").get(0).get(1).size()).isEqualTo(4);
        Decoded full = decode(store.heights(info.getFull().getVersion()).orElseThrow());
        Decoded coarse = decode(store.heights(info.getCoarse().getVersion()).orElseThrow());
        assertThat(full.busiest()).isEqualTo(json.get("stations").get(0).get(4).asDouble());
        // The same box, in cells four times as wide
        assertThat(coarse.width() * 4).isEqualTo(full.width());
        assertThat(coarse.height() * 4).isEqualTo(full.height());
        assertThat(coarse.cell()).isEqualTo(full.cell() * 4);
        assertThat(coarse.left()).isEqualTo(full.left());
        assertThat(coarse.top()).isEqualTo(full.top());
        assertThat(max(full.heights())).isBetween(0.9f, 1.3f);
        assertThat(max(coarse.heights())).isBetween(0.5f, max(full.heights()));
    }

    @Test
    void theHeightsDecodeToTheTerrainBuilt() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "kappa");
        LandscapeStore store = GtfsTestFixtures.landscapeStore(tempDir, graph);

        store.buildServed();

        Decoded full = decode(store.heights(store.current().orElseThrow().getFull().getVersion()).orElseThrow());
        AdminLandscape landscape = new AdminLandscapeView(graph, GtfsTestFixtures.NO_TRACK_LINES).get();
        double cellKm = LandscapeField.gridAround(landscape.getStations(), landscape.getStretches(), 64).cellKm();
        Grid grid = new Grid(full.left(), full.top(), full.cell(), full.width(), full.height(), cellKm);
        float[] built = LandscapeField.heights(grid, landscape.getStations(), landscape.getStretches());
        for (int i = 0; i < built.length; i++) {
            assertThat(full.heights()[i]).isCloseTo(built[i], within(1f / 4095));
        }
    }

    @Test
    void versionsChangeWithTheContentOnly() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "kappa");
        LandscapeStore store = GtfsTestFixtures.landscapeStore(tempDir, graph);
        store.buildServed();
        LandscapeInfo first = store.current().orElseThrow();
        store.buildServed();
        assertThat(store.current()).contains(first);

        // Water under everything: the heights change, the stations don't
        writeSea(tempDir.resolve("water-mask.bin"));
        store.buildServed();

        LandscapeInfo second = store.current().orElseThrow();
        assertThat(second.getStations()).isEqualTo(first.getStations());
        assertThat(second.getFull().getVersion()).isNotEqualTo(first.getFull().getVersion());
        assertThat(store.heights(first.getFull().getVersion())).isEmpty();
        assertThat(filesIn(tempDir.resolve("landscape"))).hasSize(3);
    }

    @Test
    void withoutAWaterMaskTheWaterKeepsItsSlopes() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "kappa");
        LandscapeStore store = GtfsTestFixtures.landscapeStore(tempDir, graph);

        store.buildServed();
        float slopes = sum(decode(store.heights(store.current().orElseThrow().getFull().getVersion()).orElseThrow()));
        writeSea(tempDir.resolve("water-mask.bin"));
        store.buildServed();
        float flat = sum(decode(store.heights(store.current().orElseThrow().getFull().getVersion()).orElseThrow()));

        assertThat(flat).isPositive().isLessThan(slopes / 2);
    }

    @Test
    void publishesNothingOnceAnotherGraphIsServed() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "kappa");
        LandscapeStore store = GtfsTestFixtures.landscapeStore(tempDir, graph);
        store.buildServed();
        String version = store.current().orElseThrow().getStations().getVersion();

        graph.serve(GtfsTestFixtures.network(tempDir.resolve("reload"), "epsilon").servedData(graph.todayEpochDay()));

        assertThat(store.current()).isEmpty();
        assertThat(store.stations(version)).isEmpty();
    }

    @Test
    void aBuildOvertakenByANewerGraphIsNotPublished() throws IOException {
        GtfsTestFixtures.load(tempDir.resolve("load"), "kappa");
        BinaryCacheStore.BinaryCacheData data =
                GtfsTestFixtures.binaryCacheStore(tempDir.resolve("load")).load().orElseThrow();
        TransitGraph graph = TransitGraph.withToday(GtfsTestFixtures.TODAY);
        graph.serve(data);
        AdminLandscapeView servesAnother = new AdminLandscapeView(graph, GtfsTestFixtures.NO_TRACK_LINES) {
            @Override
            public synchronized AdminLandscape get() {
                AdminLandscape landscape = super.get();
                graph.serve(data);
                return landscape;
            }
        };
        LandscapeStore store = new LandscapeStore(graph, servesAnother, new ObjectMapper(),
                tempDir.resolve("landscape"), tempDir.resolve("water-mask.bin"), 64);

        store.buildServed();

        assertThat(store.current()).isEmpty();
    }

    @Test
    void thereAreNoFilesWithoutTrainsInEurope() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "testjapan");
        LandscapeStore store = GtfsTestFixtures.landscapeStore(tempDir, graph);

        store.buildServed();

        assertThat(store.current()).isEmpty();
        assertThat(filesIn(tempDir.resolve("landscape"))).isEmpty();
    }

    /** A mask of one bit per cell that is all water, wide enough for the whole of Europe. */
    private static void writeSea(Path file) throws IOException {
        int size = 512;
        ByteBuffer mask = ByteBuffer.allocate(36 + size * size / 8).order(ByteOrder.LITTLE_ENDIAN);
        mask.putInt(1).putInt(size).putInt(size).putDouble(0.4).putDouble(0.1).putDouble(1.0 / 1024);
        while (mask.hasRemaining()) mask.put((byte) -1);
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
            out.write(mask.array());
        }
    }

    private static byte[] unzipped(Path file) throws IOException {
        try (InputStream in = new GZIPInputStream(Files.newInputStream(file))) {
            return in.readAllBytes();
        }
    }

    private static Decoded decode(Path file) throws IOException {
        ByteBuffer bytes = ByteBuffer.wrap(unzipped(file)).order(ByteOrder.LITTLE_ENDIAN);
        assertThat(bytes.getInt(0)).isEqualTo(1);
        int width = bytes.getInt(4);
        int height = bytes.getInt(8);
        int steps = bytes.getInt(12);
        int cells = width * height;
        assertThat(bytes.limit()).isEqualTo(56 + 2 * cells);
        int[] quantised = new int[cells];
        float[] heights = new float[cells];
        for (int i = 0; i < cells; i++) {
            boolean west = i % width != 0;
            boolean north = i >= width;
            int difference = (bytes.get(56 + i) & 0xff) | (bytes.get(56 + cells + i) & 0xff) << 8;
            quantised[i] = (difference + (west ? quantised[i - 1] : 0) + (north ? quantised[i - width] : 0)
                    - (west && north ? quantised[i - width - 1] : 0)) & 0xffff;
            heights[i] = (float) quantised[i] / steps;
        }
        return new Decoded(width, height, bytes.getDouble(16), bytes.getDouble(24), bytes.getDouble(32),
                bytes.getDouble(48), heights);
    }

    private static float max(float[] heights) {
        float max = 0;
        for (float height : heights) max = Math.max(max, height);
        return max;
    }

    private static float sum(Decoded decoded) {
        float sum = 0;
        for (float height : decoded.heights()) sum += height;
        return sum;
    }

    private static List<Path> filesIn(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.toList();
        }
    }
}
