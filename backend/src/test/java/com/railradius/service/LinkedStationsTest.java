package com.railradius.service;

import com.railradius.model.Station;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class LinkedStationsTest {

    private static final String SERVED = "alpha:A1";
    private static final String OTHER_SERVED = "alpha:A4";

    @TempDir
    Path tempDir;

    private TransitGraph graph;
    private Path file;

    @BeforeEach
    void loadGraph() throws IOException {
        graph = GtfsTestFixtures.load(tempDir, "alpha");
        file = tempDir.resolve(MovedStations.FILE_NAME);
    }

    @Test
    void anOldIdGivesTheStationItStandsForNow() throws IOException {
        Files.writeString(file, "alpha:OLD\t" + SERVED + "\n");

        assertThat(stationOf("alpha:OLD")).isEqualTo(SERVED);
    }

    @Test
    void anIdInUseIsNeverTakenForAnOldOne() throws IOException {
        Files.writeString(file, SERVED + "\t" + OTHER_SERVED + "\n");

        assertThat(stationOf(SERVED)).isEqualTo(SERVED);
    }

    @Test
    void anUnknownIdGivesNoStation() throws IOException {
        // The second stands for a station that is gone too, as after a deploy that left the file behind
        Files.writeString(file, "alpha:OLD\t" + SERVED + "\nalpha:OLDER\talpha:GONE\n");

        assertThat(stationOf("alpha:NOWHERE")).isNull();
        assertThat(stationOf("alpha:OLDER")).isNull();
    }

    @Test
    void aMissingOrDamagedFileStillFindsTheStationsInUse() throws IOException {
        assertThat(stationOf(SERVED)).isEqualTo(SERVED);

        // No UTF-8
        Files.write(file, new byte[]{(byte) 0xC3, 0x28, '\t', 'x', '\n'});
        assertThat(stationOf(SERVED)).isEqualTo(SERVED);
        assertThat(stationOf("alpha:OLD")).isNull();

        Files.writeString(file, "alpha:OLD\nalpha:OLD\t" + SERVED + "\textra\n");
        assertThat(stationOf(SERVED)).isEqualTo(SERVED);
        assertThat(stationOf("alpha:OLD")).isNull();
    }

    private String stationOf(String id) {
        return new LinkedStations(graph, file.resolveSibling("gtfs-store.bin").toString()).find(id)
                .map(Station::getId).orElse(null);
    }
}
