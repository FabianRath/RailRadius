package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class BuildInfoTest {

    @TempDir
    Path tempDir;

    @Test
    void theBuildInfoThatTheRailTilesScriptWritesIsRead() throws IOException {
        Path file = tempDir.resolve("build.json");
        // As scripts/rail-tiles.sh writes it
        Files.writeString(file, """
                {
                  "builtAt" : "2026-11-29T10:15:00Z",
                  "sourceHash" : "ab12",
                  "inputs" : [ "planetiler-0.10.2.jar", "rail-tiles.yml", "austria.rail.osm.pbf" ]
                }
                """);

        assertThat(BuildInfo.read(file)).contains(new BuildInfo(Instant.parse("2026-11-29T10:15:00Z"), "ab12",
                List.of("planetiler-0.10.2.jar", "rail-tiles.yml", "austria.rail.osm.pbf")));
    }

    @Test
    void aMissingBuildInfoIsEmpty() throws IOException {
        assertThat(BuildInfo.read(tempDir.resolve("build.json"))).isEmpty();
    }
}
