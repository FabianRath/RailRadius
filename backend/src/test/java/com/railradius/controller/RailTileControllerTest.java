package com.railradius.controller;

import com.railradius.dto.RailTileJson;
import com.railradius.service.PmTilesFixture;
import com.railradius.service.PmTilesFixture.Tile;
import com.railradius.service.RailTileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RailTileControllerTest {

    private static final byte[] TILE = PmTilesFixture.gzip(new byte[] {0x1a, 0x02, 0x0a, 0x00});
    private static final byte[] OTHER_TILE = PmTilesFixture.gzip(new byte[] {0x1a, 0x03, 0x0a, 0x01, 0x00});
    private static final double[] BOUNDS = {9.5, 45.7, 22.9, 49.6};
    // Tile IDs of z1: (0,0) 1, (0,1) 2, (1,1) 3, (1,0) 4
    private static final long Z1_X0_Y0 = 1;

    @TempDir
    Path tempDir;

    @Test
    void withoutBuiltTilesThereIsNoTileJsonSoTheMapKeepsItsOwnRail() {
        RailTileController controller = controller();

        assertThat(controller.tileJson().getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(controller.tile(1, 0, 0).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void builtTilesAreDescribedAsTileJsonFromTheFilesHeader() throws IOException {
        build(PmTilesFixture.write(1, 12, BOUNDS, false, List.of(new Tile(Z1_X0_Y0, 1, TILE))));

        RailTileJson tileJson = controller().tileJson().getBody();

        assertThat(tileJson).isNotNull();
        assertThat(tileJson.getTiles()).containsExactly("/tiles/rail/{z}/{x}/{y}.pbf");
        assertThat(tileJson.getMinzoom()).isEqualTo(1);
        assertThat(tileJson.getMaxzoom()).isEqualTo(12);
        assertThat(tileJson.getBounds()).isEqualTo(List.of(9.5, 45.7, 22.9, 49.6));
    }

    @Test
    void aBuiltTileIsServedGzippedAsStored() throws IOException {
        build(PmTilesFixture.write(1, 12, BOUNDS, false, List.of(new Tile(Z1_X0_Y0, 1, TILE))));

        ResponseEntity<byte[]> response = controller().tile(1, 0, 0);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getContentType()).hasToString("application/vnd.mapbox-vector-tile");
        assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_ENCODING)).isEqualTo("gzip");
        assertThat(response.getBody()).isEqualTo(TILE);
    }

    @Test
    void aTileWithoutTrackInABuiltTilesetIsEmptyNotMissing() throws IOException {
        build(PmTilesFixture.write(1, 12, BOUNDS, false, List.of(new Tile(Z1_X0_Y0, 1, TILE))));

        RailTileController controller = controller();

        assertThat(controller.tile(1, 0, 1).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(controller.tile(1, 2, 0).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(controller.tile(13, 0, 0).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void tilesInARunAndInALeafDirectoryAreFound() throws IOException {
        // z1 (0,0) and (0,1) share their bytes; (1,0) has its own
        build(PmTilesFixture.write(1, 12, BOUNDS, true, List.of(new Tile(1, 2, TILE), new Tile(4, 1, OTHER_TILE))));

        RailTileController controller = controller();

        assertThat(controller.tile(1, 0, 0).getBody()).isEqualTo(TILE);
        assertThat(controller.tile(1, 0, 1).getBody()).isEqualTo(TILE);
        assertThat(controller.tile(1, 1, 1).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(controller.tile(1, 1, 0).getBody()).isEqualTo(OTHER_TILE);
    }

    @Test
    void aRebuildMovedOverTheFileIsServedWithoutARestart() throws IOException {
        build(PmTilesFixture.write(1, 12, BOUNDS, false, List.of(new Tile(Z1_X0_Y0, 1, TILE))));
        RailTileController controller = controller();
        assertThat(controller.tile(1, 0, 0).getBody()).isEqualTo(TILE);

        build(PmTilesFixture.write(2, 10, BOUNDS, false, List.of(new Tile(4, 1, OTHER_TILE))));

        assertThat(controller.tileJson().getBody().getMinzoom()).isEqualTo(2);
        assertThat(controller.tile(1, 0, 0).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(controller.tile(1, 1, 0).getBody()).isEqualTo(OTHER_TILE);
    }

    @Test
    void anUnreadableFileCountsAsNoTiles() throws IOException {
        build(new byte[200]);

        assertThat(controller().tileJson().getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    /** As scripts/rail-tiles.sh does: written next to the file, then moved over it. */
    private void build(byte[] pmtiles) throws IOException {
        Path part = tempDir.resolve("rail-tiles.pmtiles.part");
        Files.write(part, pmtiles);
        Files.move(part, file(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private Path file() {
        return tempDir.resolve("rail-tiles.pmtiles");
    }

    private RailTileController controller() {
        return new RailTileController(new RailTileStore(file().toString()));
    }
}
