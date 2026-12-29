package com.railradius.service;

import com.railradius.model.Station;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ShownNameSearchTest {

    @Test
    void aStationIsFoundByTheNameThePageShowsInAnyLanguageOfTheNameData(@TempDir Path dir) throws Exception {
        // Made-up translations, as none of the aliases of station-aliases.txt
        StationNameData names = new StationNameData(List.of("de", "en"), List.of(new StationNameData.Place(
                "Köln", 60.0, 40.0, true, Map.of("de", "Kolonia", "en", "Colonia"))), List.of());
        TransitGraph graph = new TransitGraph(InstantSource.system(), () -> new StationNameLocalizer(names));
        GtfsTestFixtures.dataService(dir, graph, "omega").loadFromFiles();
        StationSearchIndex index = new StationSearchIndex(graph);

        for (String typed : List.of("Kolonia Hbf", "colonia", "Köln Hbf")) {
            assertThat(index.search(typed, 10, NetworkMode.LIVE)).as(typed)
                    .extracting(Station::getId).containsExactly("omega:O1");
        }
    }
}
