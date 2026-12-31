package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import java.util.zip.GZIPInputStream;

import static com.railradius.service.PmTilesFixture.gzip;
import static org.assertj.core.api.Assertions.assertThat;

class TileLayersTest {

    private static final double[] BOUNDS = {5, 45, 17, 49};
    private static final int MIN_ZOOM = 3, MAX_ZOOM = 12;
    // Enough for leaf directories, as in the world's file; each tile's place is far from the last one's, so the
    // directory doesn't compress into the first 16 KB
    private static final int MANY_TILES = 20_000;
    private static final long FIRST_TILE_OF_Z12 = PmTiles.tileId(12, 0, 0);

    @TempDir
    Path tempDir;

    @Test
    void aTileOfBothArchivesHoldsTheLowerOnesLayersThenTheUpperOnes() throws IOException {
        PmTiles joined = join(List.of(tile(100, "rail a"), tile(101, "rail b"), tile(103, "rail d")),
                List.of(tile(101, "untimed b"), tile(102, "untimed c")));

        assertThat(entries(joined)).extracting(PmTiles.Entry::tileId).containsExactly(100L, 101L, 102L, 103L);
        assertThat(texts(joined))
                .containsExactly("rail a", "rail buntimed b", "untimed c", "rail d");
        assertThat(joined.minZoom()).isEqualTo(MIN_ZOOM);
        assertThat(joined.maxZoom()).isEqualTo(MAX_ZOOM);
        assertThat(joined.boundsDeg()).containsExactly(5.0, 45.0, 17.0, 49.0);
    }

    @Test
    void aRunOfEqualTilesIsSplitOnlyWhereALineCrossesIt() throws IOException {
        PmTiles joined = join(List.of(new PmTilesFixture.Tile(100, 5, gzip(bytes("rail")))),
                List.of(tile(102, "untimed")));

        assertThat(entries(joined)).extracting(PmTiles.Entry::tileId).containsExactly(100L, 102L, 103L);
        assertThat(entries(joined)).extracting(PmTiles.Entry::runLength).containsExactly(2L, 1L, 2L);
        assertThat(texts(joined))
                .containsExactly("rail", "railuntimed", "rail");
    }

    @Test
    void anArchiveWithLeafDirectoriesIsReadBackTileByTile() throws IOException {
        List<PmTilesFixture.Tile> rail = IntStream.range(0, MANY_TILES)
                .mapToObj(i -> tile(FIRST_TILE_OF_Z12 + (long) i * i % 9_973 + i * 10_000L, "rail " + i)).toList();

        PmTiles joined = join(rail, List.of(tile(rail.get(7).tileId(), " untimed")));

        assertThat(entries(joined)).hasSize(MANY_TILES);
        assertThat(texts(joined))
                .containsExactlyElementsOf(IntStream.range(0, MANY_TILES)
                        .mapToObj(i -> "rail " + i + (i == 7 ? " untimed" : "")).toList());
    }

    private PmTiles join(List<PmTilesFixture.Tile> lower, List<PmTilesFixture.Tile> upper) throws IOException {
        Path lowerFile = Files.write(tempDir.resolve("rail.pmtiles"),
                PmTilesFixture.write(MIN_ZOOM, MAX_ZOOM, BOUNDS, false, lower));
        Path upperFile = Files.write(tempDir.resolve("untimed.pmtiles"),
                PmTilesFixture.write(MIN_ZOOM, MAX_ZOOM, BOUNDS, false, upper));
        TileLayers.join(lowerFile, upperFile, joinedFile());
        return PmTiles.read(joinedBytes());
    }

    private Path joinedFile() {
        return tempDir.resolve("joined.pmtiles");
    }

    private PmTiles.Source joinedBytes() throws IOException {
        return PmTiles.Source.of(Files.readAllBytes(joinedFile()));
    }

    private List<PmTiles.Entry> entries(PmTiles archive) throws IOException {
        return archive.entries(joinedBytes());
    }

    /** The text of the joined archive's every tile entry. */
    private List<String> texts(PmTiles archive) throws IOException {
        PmTiles.Source source = joinedBytes();
        List<String> texts = new ArrayList<>();
        for (PmTiles.Entry entry : entries(archive)) {
            byte[] gzipped = archive.bytes(source, entry);
            try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gzipped))) {
                texts.add(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return texts;
    }

    private static PmTilesFixture.Tile tile(long id, String text) {
        return new PmTilesFixture.Tile(id, 1, gzip(bytes(text)));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
