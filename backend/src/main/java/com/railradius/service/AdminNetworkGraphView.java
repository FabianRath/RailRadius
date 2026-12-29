package com.railradius.service;

import com.railradius.dto.AdminNetworkGraph;
import com.railradius.dto.AdminNetworkGraph.ConnectionEdge;
import com.railradius.dto.AdminNetworkGraph.StationNode;
import com.railradius.model.Station;
import com.railradius.service.DailyTrains.IndexPair;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class AdminNetworkGraphView {

    private final TransitGraph transitGraph;

    public AdminNetworkGraph get() {
        ServedGraph served = transitGraph.served();
        TimetableStore store = served.store();
        Set<IndexPair> connections = connections(store);
        int[] viewIndex = new int[store.stations().size()];
        Arrays.fill(viewIndex, -1);
        for (IndexPair connection : connections) {
            viewIndex[connection.first()] = 0;
            viewIndex[connection.second()] = 0;
        }
        return AdminNetworkGraph.builder()
                .stations(stations(served, store, viewIndex))
                .connections(edges(connections, viewIndex))
                .build();
    }

    private static Set<IndexPair> connections(TimetableStore store) {
        Set<IndexPair> connections = new HashSet<>();
        for (int event = 0; event < store.eventCount(); event++) {
            if (!store.hasLeg(event) || store.station(event + 1) == store.station(event)) continue;
            connections.add(IndexPair.of(store.station(event), store.station(event + 1)));
        }
        return connections;
    }

    /** Numbers the connected stations (marked 0 in viewIndex) in store order and returns them. */
    private static List<StationNode> stations(ServedGraph served, TimetableStore store, int[] viewIndex) {
        List<StationNode> stations = new ArrayList<>();
        for (int index = 0; index < viewIndex.length; index++) {
            if (viewIndex[index] < 0) continue;
            String id = store.stations().id(index);
            Station station = served.station(id);
            viewIndex[index] = stations.size();
            String name = station == null || station.getName() == null ? id : station.getName();
            stations.add(new StationNode(id, name, station == null ? null : station.getCountry()));
        }
        return stations;
    }

    private static List<ConnectionEdge> edges(Set<IndexPair> connections, int[] viewIndex) {
        return connections.stream().sorted()
                .map(connection -> new ConnectionEdge(viewIndex[connection.first()], viewIndex[connection.second()]))
                .toList();
    }
}
