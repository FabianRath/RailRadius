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
        TransitGraph graph = new TransitGraph(InstantSource.system(), () -> new StationNameLocalizer(names), Map::of);
        GtfsTestFixtures.dataService(dir, graph, "omega").loadFromFiles();
        StationSearchIndex index = new StationSearchIndex(graph);

        for (String typed : List.of("Kolonia Hbf", "colonia", "Köln Hbf")) {
            assertThat(index.search(typed, 10, NetworkMode.LIVE)).as(typed)
                    .extracting(Station::getId).containsExactly("omega:O1");
        }
    }

    // #399
    @Test
    void aStationIsFoundByTheTranslatedNameOfItsTownThatTheMapShows() {
        StationNameData names = new StationNameData(List.of("de", "en"), List.of(
                new StationNameData.Place("Karlovy Vary", 50.23, 12.87, true, Map.of("de", "Karlsbad")),
                new StationNameData.Place("Hà Nội", 21.03, 105.85, true, Map.of("de", "Hanoi", "en", "Hanoi"))),
                List.of());
        TransitGraph graph = new TransitGraph(InstantSource.system(), () -> new StationNameLocalizer(names), Map::of);
        TestNetwork network = TestNetwork.of(
                Station.builder().id("x:A").name("Karlovy Vary").country("CZ").latitude(50.23).longitude(12.87).build(),
                Station.builder().id("x:B").name("Hà Nội").country("VN").latitude(21.03).longitude(105.85).build());
        network.addTrip("T1", List.of("x:A", "x:B", "x:A"), new TripInfo(null, null, null), "S", DataQuality.EXACT);
        network.addLeg("T1", "x:A", "x:B", 1000, 1600);
        network.addLeg("T1", "x:B", "x:A", 2000, 2600);
        graph.serve(network.built().servedData(graph.todayEpochDay()));
        StationSearchIndex index = new StationSearchIndex(graph);

        assertThat(index.search("Karlsbad", 5, NetworkMode.LIVE)).extracting(Station::getId).containsExactly("x:A");
        assertThat(index.search("Hanoi", 5, NetworkMode.LIVE)).extracting(Station::getId).containsExactly("x:B");
    }
}
