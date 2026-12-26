package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.StopIds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class NetworkRegionsTest {

    private static final TripInfo NO_INFO = new TripInfo(null, null, null);
    private static final Map<String, String> REGIONS = Map.of("KA", "kappa-region", "LA", "lambda-region");

    @Test
    void stationsInEuropeAndInAmericaGetTheirOwnRegions(@TempDir Path dir) throws IOException {
        RailNetwork network = GtfsTestFixtures.networkWithWorldBorders(dir, "alpha", "beta", "testamerica");

        assertThat(regionsBySource(network)).containsOnly(Map.entry("alpha", Set.of("europe")),
                Map.entry("beta", Set.of("europe")), Map.entry("testamerica", Set.of("north-america")));
    }

    @Test
    void noTripCallsAtStationsOfTwoRegions(@TempDir Path dir) throws IOException {
        RailNetwork network = GtfsTestFixtures.networkWithWorldBorders(dir, "alpha", "beta", "pi", "rho",
                "testamerica");

        // alpha's A3 was merged into beta's B1, and pi's St Pancras with rho's, so those trips cross sources
        assertThat(TestNetwork.tripIds(network)).allSatisfy(tripId -> assertThat(
                TestNetwork.stopsOnTrip(network, tripId).stream()
                .map(stopId -> network.getStation(stopId).getRegion()).distinct()).hasSize(1));
    }

    @Test
    void aNetworkAcrossTwoRegionsTakesTheRegionOfMostOfItsStations() {
        TestNetwork network = new TestNetwork();
        addStation(network, "x:A", "KA");
        addStation(network, "x:B", "KA");
        addStation(network, "x:C", "LA");
        network.addTrip("x:T1", List.of("x:A", "x:B"), NO_INFO, null, DataQuality.EXACT);
        network.addTrip("x:T2", List.of("x:B", "x:C"), NO_INFO, null, DataQuality.EXACT);

        new NetworkRegions(REGIONS).assign(network.built());

        assertThat(network.built().stations()).extracting(Station::getRegion).containsOnly("kappa-region");
    }

    @Test
    void stationsOutsideTheListedCountriesTakeTheRegionOfTheirNetwork() {
        TestNetwork network = new TestNetwork();
        addStation(network, "x:D", "LA");
        addStation(network, "x:E", null);
        addStation(network, "x:F", "ZZ");
        network.addTrip("x:T3", List.of("x:D", "x:E"), NO_INFO, null, DataQuality.EXACT);

        new NetworkRegions(REGIONS).assign(network.built());

        assertThat(network.built().getStation("x:E").getRegion()).isEqualTo("lambda-region");
        assertThat(network.built().getStation("x:F").getRegion()).isEqualTo(NetworkRegions.OTHER);
    }

    private static void addStation(TestNetwork network, String id, String country) {
        network.addStationIfAbsent(Station.builder().id(id).name(id).country(country).build());
    }

    private static Map<String, Set<String>> regionsBySource(RailNetwork network) {
        return network.stations().stream().collect(Collectors.groupingBy(
                station -> StopIds.source(station.getId()),
                Collectors.mapping(Station::getRegion, Collectors.toSet())));
    }
}
