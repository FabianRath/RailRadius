package com.railradius.controller;

import com.railradius.dto.TileJson;
import com.railradius.service.PmTilesFixture;
import com.railradius.service.PmTilesFixture.Tile;
import com.railradius.service.TileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TileControllerTest {

    private static final byte[] TILE = PmTilesFixture.gzip(new byte[] {0x1a, 0x02, 0x0a, 0x00});
    private static final byte[] OTHER_TILE = PmTilesFixture.gzip(new byte[] {0x1a, 0x03, 0x0a, 0x01, 0x00});
    private static final double[] BOUNDS = {9.5, 45.7, 22.9, 49.6};
    // Tile IDs of z1: (0,0) 1, (0,1) 2, (1,1) 3, (1,0) 4
    private static final long Z1_X0_Y0 = 1;

    @TempDir
    Path tempDir;

    @Test
    void withoutBuiltTilesThereIsNoTileJsonSoTheMapKeepsItsOwnRail() {
        TileController controller = controller();

        assertThat(controller.tileJson("rail").getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(controller.unversionedRailTile(1, 0, 0).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(controller.tile("rail", "0", 1, 0, 0).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void builtTilesAreDescribedAsTileJsonFromTheFilesHeader() throws IOException {
        build(oneTile());

        TileJson tileJson = controller().tileJson("rail").getBody();

        assertThat(tileJson).isNotNull();
        assertThat(tileJson.getTiles()).singleElement().asString().matches("/tiles/rail/[0-9a-f]+/\\{z}/\\{x}/\\{y}\\.pbf");
        assertThat(tileJson.getMinzoom()).isEqualTo(1);
        assertThat(tileJson.getMaxzoom()).isEqualTo(12);
        assertThat(tileJson.getBounds()).isEqualTo(List.of(9.5, 45.7, 22.9, 49.6));
        assertThat(controller().tileJson("rail").getHeaders().getCacheControl()).isEqualTo("no-cache");
    }

    @Test
    void aBuiltTileIsServedGzippedAsStored() throws IOException {
        build(oneTile());

        ResponseEntity<byte[]> response = current(controller(), 1, 0, 0);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getContentType()).hasToString("application/vnd.mapbox-vector-tile");
        assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_ENCODING)).isEqualTo("gzip");
        assertThat(response.getBody()).isEqualTo(TILE);
    }

    @Test
    void aTileWithoutTrackInABuiltTilesetIsEmptyNotMissing() throws IOException {
        build(oneTile());

        TileController controller = controller();

        assertThat(current(controller, 1, 0, 1).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(current(controller, 12, 4095, 4095).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void aTileOutsideTheFilesZoomsOrGridIsMissing() throws IOException {
        build(oneTile());

        TileController controller = controller();

        for (ResponseEntity<byte[]> response : List.of(current(controller, 0, 0, 0), current(controller, 13, 0, 0),
                current(controller, 1, 2, 0), current(controller, 1, 0, -1))) {
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        }
        assertThat(controller.tile("relief", "0", 1, 0, 0).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void tilesInARunAndInALeafDirectoryAreFound() throws IOException {
        // z1 (0,0) and (0,1) share their bytes; (1,0) has its own
        build(PmTilesFixture.write(1, 12, BOUNDS, true, List.of(new Tile(1, 2, TILE), new Tile(4, 1, OTHER_TILE))));

        TileController controller = controller();

        assertThat(current(controller, 1, 0, 0).getBody()).isEqualTo(TILE);
        assertThat(current(controller, 1, 0, 1).getBody()).isEqualTo(TILE);
        assertThat(current(controller, 1, 1, 1).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(current(controller, 1, 1, 0).getBody()).isEqualTo(OTHER_TILE);
    }

    @Test
    void aRebuildMovedOverTheFileIsServedWithoutARestart() throws IOException {
        build(oneTile());
        TileController controller = controller();
        assertThat(current(controller, 1, 0, 0).getBody()).isEqualTo(TILE);

        build(PmTilesFixture.write(1, 10, BOUNDS, false, List.of(new Tile(4, 1, OTHER_TILE))));

        assertThat(controller.tileJson("rail").getBody().getMaxzoom()).isEqualTo(10);
        assertThat(current(controller, 1, 0, 0).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(current(controller, 1, 1, 0).getBody()).isEqualTo(OTHER_TILE);
    }

    @Test
    void anUnreadableFileCountsAsNoTiles() throws IOException {
        build(new byte[200]);

        assertThat(controller().tileJson("rail").getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void aTileUnderTheFilesVersionMayBeKeptForAYear() throws IOException {
        build(oneTile());
        TileController controller = controller();

        for (ResponseEntity<byte[]> response : List.of(current(controller, 1, 0, 0), current(controller, 1, 0, 1))) {
            assertThat(response.getHeaders().getCacheControl()).isEqualTo("max-age=31536000, public, immutable");
        }
    }

    @Test
    void anotherBuildHasAnotherVersionAndTheOldOneGetsItsTileNotToBeKept() throws IOException {
        build(oneTile());
        TileController controller = controller();
        String before = version(controller);

        // The same header but for the lengths of its tile data
        build(PmTilesFixture.write(1, 12, BOUNDS, false, List.of(new Tile(Z1_X0_Y0, 1, OTHER_TILE))));
        ResponseEntity<byte[]> response = controller.tile("rail", before, 1, 0, 0);

        assertThat(version(controller)).isNotEqualTo(before);
        assertThat(response.getBody()).isEqualTo(OTHER_TILE);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(controller.tile("rail", before, 1, 0, 1).getHeaders().getCacheControl()).isEqualTo("no-store");
    }

    @Test
    void theAddressWithoutAVersionStillAnswersAsBefore() throws IOException {
        build(oneTile());
        TileController controller = controller();

        ResponseEntity<byte[]> response = controller.unversionedRailTile(1, 0, 0);

        assertThat(response.getBody()).isEqualTo(TILE);
        assertThat(response.getHeaders().getCacheControl()).isNull();
        assertThat(controller.unversionedRailTile(1, 0, 1).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void theSameFileUploadedAgainKeepsItsVersionAndOtherDirectoriesGiveAnother() throws IOException {
        // Same header, same bytes of tile data: only which tile is how long differs
        byte[] first = leafed(new byte[] {1}, new byte[] {2, 2});
        byte[] second = leafed(new byte[] {2, 2}, new byte[] {1});
        build(first);
        TileController controller = controller();
        String before = version(controller);

        build(second);
        String other = version(controller);
        build(first);

        assertThat(other).isNotEqualTo(before);
        assertThat(version(controller)).isEqualTo(before);
        assertThat(version(controller())).isEqualTo(before);
    }

    @Test
    void brotliTilesAreServedAsStoredAndNamedSo() throws IOException {
        byte[] brotli = {0x0b, 0x01, (byte) 0x80, 0x1a, 0x03};
        build(PmTilesFixture.write(1, 12, BOUNDS, 0, PmTilesFixture.BROTLI, List.of(new Tile(Z1_X0_Y0, 1, brotli))));

        ResponseEntity<byte[]> response = current(controller(), 1, 0, 0);

        assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_ENCODING)).isEqualTo("br");
        assertThat(response.getBody()).isEqualTo(brotli);
    }

    @Test
    void withoutItsBigFileTheBaseMapComesFromTheSmallOne() throws IOException {
        TileController controller = controller(small());

        assertThat(controller.tileJson("base").getBody().getMaxzoom()).isEqualTo(1);
        assertThat(baseTile(controller, 1, 0, 0).getBody()).isEqualTo(OTHER_TILE);
        assertThat(baseTile(controller, 2, 0, 0).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void theBigFileTakesTheSmallOnesPlaceOnceItIsThere() throws IOException {
        TileController controller = controller(small());
        String small = version(controller.tileJson("base").getBody().getTiles().getFirst(), "base");

        Files.write(tempDir.resolve("base-tiles.pmtiles"), oneTile());

        assertThat(controller.tileJson("base").getBody().getMaxzoom()).isEqualTo(12);
        assertThat(baseTile(controller, 1, 0, 0).getBody()).isEqualTo(TILE);
        // Not outside the big one's range, though the small one covers it
        assertThat(baseTile(controller, 0, 0, 0).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(controller.tile("base", small, 1, 0, 0).getHeaders().getCacheControl()).isEqualTo("no-store");
    }

    @Test
    void aDamagedBigFileLeavesTheSmallOne() throws IOException {
        Files.write(tempDir.resolve("base-tiles.pmtiles"), new byte[200]);

        assertThat(controller(small()).tileJson("base").getBody().getMaxzoom()).isEqualTo(1);
    }

    @Test
    void theSmallBaseMapInTheJarIsTheWholeWorldToZoom5InBrotli() {
        TileController controller = controller(new ClassPathResource("map/base-tiles-small.pmtiles"));

        TileJson tileJson = controller.tileJson("base").getBody();

        assertThat(tileJson.getMinzoom()).isZero();
        assertThat(tileJson.getMaxzoom()).isEqualTo(5);
        assertThat(tileJson.getBounds()).containsExactly(-180.0, -85.0511, 180.0, 85.0511);
        ResponseEntity<byte[]> world = baseTile(controller, 0, 0, 0);
        assertThat(world.getHeaders().getFirst(HttpHeaders.CONTENT_ENCODING)).isEqualTo("br");
        assertThat(world.getBody()).isNotEmpty();
        assertThat(baseTile(controller, 5, 17, 10).getBody()).isNotEmpty();
    }

    /** The small base map of the jar: zooms 0 and 1, with {@code OTHER_TILE} at z0 and z1 (0,0). */
    private static Resource small() {
        return new ByteArrayResource(PmTilesFixture.write(0, 1, BOUNDS, false, List.of(new Tile(0, 2, OTHER_TILE))));
    }

    private static byte[] leafed(byte[] first, byte[] second) {
        return PmTilesFixture.write(1, 12, BOUNDS, true, List.of(new Tile(1, 1, first), new Tile(2, 1, second)));
    }

    private static ResponseEntity<byte[]> baseTile(TileController controller, int zoom, int x, int y) {
        String address = controller.tileJson("base").getBody().getTiles().getFirst();
        return controller.tile("base", version(address, "base"), zoom, x, y);
    }

    private static String version(String address, String set) {
        return address.substring(("/tiles/" + set + "/").length(), address.indexOf("/{z}"));
    }

    private static ResponseEntity<byte[]> current(TileController controller, int zoom, int x, int y) {
        return controller.tile("rail", version(controller), zoom, x, y);
    }

    private static String version(TileController controller) {
        String address = controller.tileJson("rail").getBody().getTiles().getFirst();
        return version(address, "rail");
    }

    /** Zooms 1 to 12 with {@code TILE} at z1 (0,0). */
    private static byte[] oneTile() {
        return PmTilesFixture.write(1, 12, BOUNDS, false, List.of(new Tile(Z1_X0_Y0, 1, TILE)));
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

    private TileController controller() {
        return controller(new ClassPathResource("no-such-tiles.pmtiles"));
    }

    private TileController controller(Resource smallBase) {
        return new TileController(new TileStore(file().toString(), tempDir.resolve("base-tiles.pmtiles").toString(),
                smallBase));
    }
}
