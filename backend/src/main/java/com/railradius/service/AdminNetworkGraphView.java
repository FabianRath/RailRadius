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
        boolean[] connected = connectedStations(store.stations().size(), connections);
        int[] viewIndex = new int[connected.length];
        Arrays.fill(viewIndex, -1);
        List<StationNode> stations = stations(served, store, connected, viewIndex);
        List<ConnectionEdge> edges = edges(connections, viewIndex);
        int locatedConnectionCount = edges.size();
        return AdminNetworkGraph.builder()
                .stations(stations)
                .connections(edges)
                .stationsWithoutCoordinates(countConnected(connected) - stations.size())
                .connectionsWithoutCoordinates(connections.size() - locatedConnectionCount)
                .build();
    }

    private static Set<Long> connections(TimetableStore store) {
        Set<Long> connections = new HashSet<>();
        for (int station = 0; station < store.stations().size(); station++) {
            for (int position = store.departuresStart(station); position < store.departuresEnd(station); position++) {
                int event = store.departureEventAt(position);
                if (!store.hasLeg(event)) continue;
                int next = store.station(event + 1);
                connections.add(connectionKey(Math.min(station, next), Math.max(station, next)));
            }
        }
        return connections;
    }

    private static boolean[] connectedStations(int stationCount, Set<Long> connections) {
        boolean[] connected = new boolean[stationCount];
        for (long connection : connections) {
            connected[stationIndex(connection, true)] = true;
            connected[stationIndex(connection, false)] = true;
        }
        return connected;
    }

    private static List<StationNode> stations(ServedGraph served, TimetableStore store, boolean[] connected,
                                               int[] viewIndex) {
        List<StationNode> stations = new ArrayList<>();
        for (int index = 0; index < connected.length; index++) {
            if (!connected[index]) continue;
            String id = store.stations().id(index);
            Station station = served.station(id);
            if (!hasCoordinates(station)) continue;
            viewIndex[index] = stations.size();
            stations.add(StationNode.builder()
                    .id(id)
                    .name(station.getName() == null ? id : station.getName())
                    .latitude(station.getLatitude())
                    .longitude(station.getLongitude())
                    .build());
        }
        return stations;
    }

    private static List<ConnectionEdge> edges(Set<Long> connections, int[] viewIndex) {
        List<Long> sorted = connections.stream().sorted().toList();
        List<ConnectionEdge> edges = new ArrayList<>(sorted.size());
        for (long connection : sorted) {
            int from = viewIndex[stationIndex(connection, true)];
            int to = viewIndex[stationIndex(connection, false)];
            if (from < 0 || to < 0) continue;
            edges.add(new ConnectionEdge(from, to));
        }
        return edges;
    }

    private static int countConnected(boolean[] connected) {
        int count = 0;
        for (boolean station : connected) {
            if (station) count++;
        }
        return count;
    }

    private static boolean hasCoordinates(Station station) {
        return station != null && station.getLatitude() != null && station.getLongitude() != null
                && Double.isFinite(station.getLatitude()) && Double.isFinite(station.getLongitude());
    }

    private static long connectionKey(int from, int to) {
        return ((long) from << Integer.SIZE) | (to & 0xffff_ffffL);
    }

    private static int stationIndex(long connection, boolean from) {
        return from ? (int) (connection >>> Integer.SIZE) : (int) connection;
    }
}
