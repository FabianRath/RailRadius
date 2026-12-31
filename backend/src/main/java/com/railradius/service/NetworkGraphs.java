package com.railradius.service;

import com.railradius.dto.NetworkGraph;
import com.railradius.model.Station;
import com.railradius.service.DailyTrains.IndexPair;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The served graph as stations and links (#325, #466). */
final class NetworkGraphs {

    private NetworkGraphs() {
    }

    /**
     * Every station a trip runs to or from, in store order, and each pair of stations a trip runs between without
     * stopping once, whichever direction and however many trips.
     */
    static NetworkGraph of(ServedGraph served) {
        TimetableStore store = served.store();
        Set<IndexPair> connections = connections(store);
        int[] position = new int[store.stations().size()];
        Arrays.fill(position, -1);
        for (IndexPair connection : connections) {
            position[connection.first()] = 0;
            position[connection.second()] = 0;
        }
        List<NetworkGraph.Station> stations = stations(served, store, position);
        int[] links = connections.stream().sorted()
                .flatMapToInt(pair -> Arrays.stream(new int[] {position[pair.first()], position[pair.second()]}))
                .toArray();
        return new NetworkGraph(stations, links);
    }

    private static Set<IndexPair> connections(TimetableStore store) {
        Set<IndexPair> connections = new HashSet<>();
        for (int event = 0; event < store.eventCount(); event++) {
            if (!store.hasLeg(event) || store.station(event + 1) == store.station(event)) continue;
            connections.add(IndexPair.of(store.station(event), store.station(event + 1)));
        }
        return connections;
    }

    /** Numbers the connected stations (marked 0 in position) in store order and returns them. */
    private static List<NetworkGraph.Station> stations(ServedGraph served, TimetableStore store, int[] position) {
        List<NetworkGraph.Station> stations = new ArrayList<>();
        for (int index = 0; index < position.length; index++) {
            if (position[index] < 0) continue;
            String id = store.stations().id(index);
            Station station = served.station(id);
            position[index] = stations.size();
            String name = station == null || station.getName() == null ? id : station.getName();
            stations.add(new NetworkGraph.Station(id, name, station == null ? null : station.getCountry()));
        }
        return stations;
    }
}
