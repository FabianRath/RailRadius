package com.railradius.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class MapNamesStoreTest {

    @TempDir
    private Path dir;
    private TransitGraph graph;
    private MapNamesStore store;
    private String region;

    @BeforeEach
    void build() throws IOException {
        graph = GtfsTestFixtures.load(dir.resolve("first"), "alpha");
        store = store(graph);
        store.buildServed();
        region = StoreRegion.regionOf(graph.served(), "alpha:A1");
    }

    @Test
    void theServedStationsAreNumberedInFilesNamedByTheirVersion() {
        String version = store.currentVersion().orElseThrow();

        StationNumbering numbering = store.numbering(graph.served(), region).orElseThrow();
        assertThat(store.stationIds(version, region).orElseThrow().ids())
                .containsExactlyElementsOf(numbering.stations().stream().map(station -> station.getId()).toList());
        assertThat(store.file(version, region, "next.bin")).isPresent();
        // A language without names of its own shows the romanized ones
        assertThat(store.file(version, region, "hubs-fr.json").orElseThrow().getFileName().toString())
                .isEqualTo("hubs.json.gz");
    }

    @Test
    void theVersionBeforeStaysForOneRefreshAndARestartFindsIt() throws IOException {
        String first = store.currentVersion().orElseThrow();
        TransitGraph second = GtfsTestFixtures.load(dir.resolve("second"), "beta");
        MapNamesStore restarted = store(second);
        assertThat(restarted.currentVersion()).isEmpty();
        assertThat(restarted.has(first)).isTrue();

        restarted.buildServed();

        String current = restarted.currentVersion().orElseThrow();
        assertThat(current).isNotEqualTo(first);
        assertThat(restarted.has(first)).isTrue();
        assertThat(restarted.stationIds(first, region).orElseThrow().ids()).contains("alpha:A1");

        MapNamesStore third = store(GtfsTestFixtures.load(dir.resolve("third"), "alpha", "beta"));
        third.buildServed();

        assertThat(third.has(first)).isFalse();
        assertThat(third.has(current)).isTrue();
        assertThat(Files.exists(dir.resolve("names").resolve(first))).isFalse();
    }

    @Test
    void aVersionWithoutItsMarkerIsNeverServedAndGoesWithTheNextBuild() throws IOException {
        Path half = Files.createDirectories(dir.resolve("names").resolve("0123456789abcdef").resolve(region));
        Files.writeString(half.resolve("next.bin"), "half");

        assertThat(store.has("0123456789abcdef")).isFalse();
        assertThat(store.file("0123456789abcdef", region, "next.bin")).isEmpty();
        store.buildServed();

        assertThat(half).doesNotExist();
    }

    @Test
    void namesThatAreNoFileOfAVersionAreNotServed() {
        String version = store.currentVersion().orElseThrow();

        assertThat(store.file("..", region, "next.bin")).isEmpty();
        assertThat(store.file(version, "..", "next.bin")).isEmpty();
        assertThat(store.file(version, region, "stations.json")).isEmpty();
        assertThat(store.file(version, region, "../complete")).isEmpty();
    }

    @Test
    void nothingIsCurrentOnceAnotherGraphIsServed() throws IOException {
        TransitGraph other = GtfsTestFixtures.load(dir.resolve("other"), "beta");

        assertThat(store.numbering(other.served(), region)).isEmpty();
    }

    private MapNamesStore store(TransitGraph served) {
        return new MapNamesStore(served, new JsonMapper(), dir.resolve("names"),
                () -> new StationNameLocalizer(StationNameData.EMPTY));
    }
}
