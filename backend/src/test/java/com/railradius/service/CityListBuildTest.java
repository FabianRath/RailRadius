package com.railradius.service;

import com.railradius.service.CityListBuild.Choices;
import com.railradius.service.CityListBuild.Served;
import com.railradius.service.CityRules.ListedCity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** The list of cities a search can start from (#423), written from gtfs-mini's sprawl feed. */
class CityListBuildTest {

    private static final int PEOPLE = 300_000;
    private static final OsmCity SPRAWL = new OsmCity("Sprawl", "Sprawl", PEOPLE, 30.0, 10.0);
    private static final OsmCity HILLTON = new OsmCity("Hillton", "Hillton", 0, 30.0, 10.06);
    private static final OsmCity OTHER_SPRAWL = new OsmCity("Sprawl", "Sprawl", PEOPLE - 1, 30.0, 14.0);
    private static final Choices NONE = new Choices(List.of(), Set.of(), Set.of());

    @TempDir
    Path tempDir;
    private Served served;

    @BeforeEach
    void load() throws IOException {
        ServedGraph graph = GtfsTestFixtures.load(tempDir, "sprawl").served();
        served = new Served(graph.stations().values(), graph.store(), Map.of());
    }

    // Left out are Market, which North's trains pass, West, which adds one station, the airport, and Hill, in Hillton
    @Test
    void aCityStartsAtEachStationWhoseTrainsGoSomewhereElse() {
        assertThat(cities(NONE, List.of(), SPRAWL, HILLTON))
                .containsExactly(new ListedCity("city:sprawl", "Sprawl", ids("N1", "F1", "E1")));
    }

    @Test
    void aCityWithoutASecondStationWorthItOrWithFewPeopleIsNotListed() {
        Choices oneLeft = new Choices(List.of(), Set.copyOf(ids("F1", "E1")), Set.of());
        OsmCity small = new OsmCity("Sprawl", "Sprawl", CityListBuild.MIN_PEOPLE - 1, 30.0, 10.0);

        assertThat(cities(oneLeft, List.of(), SPRAWL, HILLTON)).isEmpty();
        assertThat(cities(NONE, List.of(), small, HILLTON)).isEmpty();
        assertThat(cities(new Choices(List.of(), Set.of(), Set.of("Sprawl")), List.of(), SPRAWL, HILLTON)).isEmpty();
    }

    @Test
    void ofTwoCitiesOfOneNameTheLargerGetsThePlainId() {
        assertThat(cities(NONE, List.of(), OTHER_SPRAWL, SPRAWL, HILLTON)).containsExactly(
                new ListedCity("city:sprawl", "Sprawl", ids("N1", "F1", "E1")),
                new ListedCity("city:sprawl-2", "Sprawl", ids("K1", "K2")));
    }

    @Test
    void aCityKeepsTheIdThatLinksHoldAlsoWhenItsStationGotAnother() {
        List<ListedCity> before = List.of(new ListedCity("city:sprawl", "Sprawl", List.of("sprawl:old")));
        Served moved = new Served(served.stations(), served.store(), Map.of("sprawl:old", "sprawl:K1"));

        assertThat(CityListBuild.cities(moved, List.of(SPRAWL, OTHER_SPRAWL, HILLTON), NONE, before))
                .containsExactly(new ListedCity("city:sprawl", "Sprawl", ids("K1", "K2")),
                        new ListedCity("city:sprawl-2", "Sprawl", ids("N1", "F1", "E1")));
    }

    @Test
    void aCityListedByHandIsTakenOverAsItIs() {
        ListedCity byHand = new ListedCity("city:sprawl", "Sprawl", ids("M1", "W1"));

        assertThat(cities(new Choices(List.of(byHand), Set.of(), Set.of()), List.of(), SPRAWL, HILLTON))
                .containsExactly(byHand);
    }

    @Test
    void aCityIsNamedAsItsStationsAre() {
        OsmCity otherScript = new OsmCity("斯普罗市", "Sprawl", PEOPLE, 30.0, 10.0);

        assertThat(cities(NONE, List.of(), otherScript, HILLTON)).extracting(ListedCity::name)
                .containsExactly("Sprawl");
    }

    @Test
    void osmsDistrictsAreNoCitiesAndItsNumbersMayBeGrouped() {
        Map<String, String> tags = Map.of("place", "city", "name", "Alacant / Alicante", "name:en", "Alicante",
                "population", "351 893");

        assertThat(OsmCity.of(383_000_000, -4_800_000, tags)).hasValueSatisfying(city -> {
            assertThat(city.population()).isEqualTo(351_893);
            assertThat(city.names()).containsExactly("Alacant", "Alicante");
        });
        assertThat(OsmCity.of(0, 0, Map.of("place", "city", "name", "台東区"))).isEmpty();
        assertThat(OsmCity.of(0, 0, Map.of("place", "village", "name", "Hill"))).isEmpty();
    }

    private List<ListedCity> cities(Choices choices, List<ListedCity> before, OsmCity... places) {
        return CityListBuild.cities(served, List.of(places), choices, before);
    }

    private static List<String> ids(String... stops) {
        return List.of(stops).stream().map(stop -> "sprawl:" + stop).toList();
    }
}
