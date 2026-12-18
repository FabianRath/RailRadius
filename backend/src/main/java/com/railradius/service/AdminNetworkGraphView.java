package com.railradius.service;

import com.railradius.dto.AdminNetworkGraph;
import com.railradius.dto.AdminNetworkGraph.ConnectionEdge;
import com.railradius.dto.AdminNetworkGraph.StationNode;
import com.railradius.model.Station;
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
        Set<Long> connections = connections(store);
        int[] viewIndex = new int[store.stations().size()];
        Arrays.fill(viewIndex, -1);
        for (long connection : connections) {
            viewIndex[stationIndex(connection, true)] = 0;
            viewIndex[stationIndex(connection, false)] = 0;
        }
        return AdminNetworkGraph.builder()
                .stations(stations(served, store, viewIndex))
                .connections(edges(connections, viewIndex))
                .build();
    }

    private static Set<Long> connections(TimetableStore store) {
        Set<Long> connections = new HashSet<>();
        for (int station = 0; station < store.stations().size(); station++) {
            for (int position = store.departuresStart(station); position < store.departuresEnd(station); position++) {
                int event = store.departureEventAt(position);
                if (!store.hasLeg(event)) continue;
                int next = store.station(event + 1);
                if (next == station) continue;
                connections.add(connectionKey(Math.min(station, next), Math.max(station, next)));
            }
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

    private static List<ConnectionEdge> edges(Set<Long> connections, int[] viewIndex) {
        return connections.stream().sorted()
                .map(connection -> new ConnectionEdge(viewIndex[stationIndex(connection, true)],
                        viewIndex[stationIndex(connection, false)]))
                .toList();
    }

    private static long connectionKey(int from, int to) {
        return ((long) from << Integer.SIZE) | (to & 0xffff_ffffL);
    }

    private static int stationIndex(long connection, boolean from) {
        return from ? (int) (connection >>> Integer.SIZE) : (int) connection;
    }
}
