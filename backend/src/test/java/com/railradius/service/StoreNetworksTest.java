package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class StoreNetworksTest {

    @Test
    void feedsThatShareNoStationAreSeparateNetworks(@TempDir Path dir) throws IOException {
        TimetableStore store = TimetableStore.build(GtfsTestFixtures.network(dir, "alpha", "zeta"));
        StoreNetworks.Network alpha = store.networkOf(station(store, "alpha:A1"));
        StoreNetworks.Network zeta = store.networkOf(station(store, "zeta:Z1"));

        assertThat(alpha).isNotEqualTo(zeta);
        assertThat(stationIdsOf(store, alpha)).allMatch(id -> id.startsWith("alpha:"));
        assertThat(stationIdsOf(store, zeta)).allMatch(id -> id.startsWith("zeta:"));
        assertThat(alpha.tripCount() + zeta.tripCount()).isEqualTo(store.tripCount());
        assertThat(station(store, "zeta:Z1")).isBetween(zeta.firstStation(), zeta.endStation() - 1);
    }

    @Test
    void aStationMergedAcrossFeedsJoinsTheirNetworks(@TempDir Path dir) throws IOException {
        TimetableStore store = TimetableStore.build(GtfsTestFixtures.network(dir, "alpha", "beta"));

        assertThat(store.networkOf(station(store, "alpha:A1"))).isEqualTo(store.networkOf(station(store, "beta:B2")));
    }

    private static int station(TimetableStore store, String id) {
        return store.stations().indexOf(id).orElseThrow();
    }

    /** The IDs of every station the network's trips stop at. */
    private static List<String> stationIdsOf(TimetableStore store, StoreNetworks.Network network) {
        return IntStream.range(network.firstTrip(), network.endTrip())
                .map(position -> network.trips()[position])
                .flatMap(trip -> IntStream.range(store.firstEvent(trip), store.endEvent(trip)))
                .mapToObj(event -> store.stations().id(store.station(event)))
                .toList();
    }
}
