package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PmTilesTest {

    @Test
    void tileIdsFollowTheHilbertCurveAfterTheLowerZooms() {
        // The spec's examples
        assertThat(PmTiles.tileId(0, 0, 0)).isZero();
        assertThat(PmTiles.tileId(1, 0, 0)).isEqualTo(1);
        assertThat(PmTiles.tileId(1, 0, 1)).isEqualTo(2);
        assertThat(PmTiles.tileId(1, 1, 1)).isEqualTo(3);
        assertThat(PmTiles.tileId(1, 1, 0)).isEqualTo(4);
        assertThat(PmTiles.tileId(2, 0, 0)).isEqualTo(5);
        assertThat(PmTiles.tileId(12, 3423, 1763)).isEqualTo(19078479);
    }

    @Test
    void tilesAreFoundThroughManyLeafDirectoriesFromManyThreads() throws IOException {
        long first = PmTiles.tileId(6, 0, 0);
        List<PmTilesFixture.Tile> tiles = IntStream.range(0, 4096)
                .mapToObj(i -> new PmTilesFixture.Tile(first + i, 1, new byte[] {(byte) i, (byte) (i >> 8)}))
                .toList();
        PmTiles.Source source = PmTiles.Source.of(
                PmTilesFixture.write(6, 6, new double[] {-180, -85, 180, 85}, 100, PmTilesFixture.GZIP, tiles));
        PmTiles archive = PmTiles.read(source);

        IntStream.range(0, 4096).parallel().forEach(i -> {
            int x = i % 64, y = i / 64;
            assertThat(tile(archive, source, x, y)).isEqualTo(tiles.get((int) (PmTiles.tileId(6, x, y) - first)).bytes());
        });
        assertThat(archive.entries(source)).hasSize(4096);
    }

    @Test
    void aFileCutShortIsAnErrorWhereItIsReadNotAWrongTile() throws IOException {
        byte[] file = PmTilesFixture.write(1, 1, new double[] {-180, -85, 180, 85}, true,
                List.of(new PmTilesFixture.Tile(1, 1, new byte[] {1, 2, 3})));
        PmTiles.Source cut = PmTiles.Source.of(Arrays.copyOf(file, PmTiles.HEADER_BYTES));

        assertThatThrownBy(() -> PmTiles.read(cut)).isInstanceOf(IOException.class);
    }

    private static byte[] tile(PmTiles archive, PmTiles.Source source, int x, int y) {
        try {
            return archive.tile(source, 6, x, y).orElseThrow();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
