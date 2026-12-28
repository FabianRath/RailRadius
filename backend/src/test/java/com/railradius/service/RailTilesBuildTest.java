package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import static com.railradius.service.PmTilesFixture.gzip;
import static org.assertj.core.api.Assertions.assertThat;

class RailTilesBuildTest {

    private static final double[] BOUNDS = {5, 45, 17, 49};
    private static final FileTime BUILT = FileTime.from(Instant.EPOCH);

    @TempDir
    Path tempDir;

    @Test
    void theLayersAreJoinedAgainAfterAChangeToThisClassOrALayer() throws IOException {
        Path rail = layer("rail"), untimed = layer("untimed"), tiles = tempDir.resolve("rail-tiles.pmtiles");
        RailTilesBuild.join(rail, untimed, tiles, List.of(rail));
        Path stamp = tempDir.resolve("rail-tiles.pmtiles.stamp");
        String version = CodeVersion.of(RailTilesBuild.class);
        // This class decides which layer lies below, so TileLayers alone is not the code the tiles come from
        assertThat(Files.readString(stamp)).contains(version);

        Files.setLastModifiedTime(tiles, BUILT);
        RailTilesBuild.join(rail, untimed, tiles, List.of(rail));
        assertThat(Files.getLastModifiedTime(tiles)).as("nothing changed").isEqualTo(BUILT);

        Files.writeString(stamp, Files.readString(stamp).replace(version, "another version"));
        RailTilesBuild.join(rail, untimed, tiles, List.of(rail));
        assertThat(Files.getLastModifiedTime(tiles)).as("other code").isNotEqualTo(BUILT);

        Files.setLastModifiedTime(tiles, BUILT);
        RailTilesBuild.join(rail, layer("other lines"), tiles, List.of(rail));
        assertThat(Files.getLastModifiedTime(tiles)).as("another layer").isNotEqualTo(BUILT);
    }

    private Path layer(String content) throws IOException {
        return Files.write(tempDir.resolve(content + ".pmtiles"), PmTilesFixture.write(3, 12, BOUNDS, false,
                List.of(new PmTilesFixture.Tile(100, 1, gzip(content.getBytes())))));
    }
}
