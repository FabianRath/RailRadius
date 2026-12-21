package com.railradius.service;

import com.railradius.dto.AdminNetworkGraph;
import com.railradius.dto.AdminNetworkGraph.ConnectionEdge;
import com.railradius.dto.AdminNetworkGraph.StationNode;
import com.railradius.model.Station;
import com.railradius.util.StopIds;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** PROTOTYPE of the rail landscape: the network graph plus coordinates and trains per day. Not for merging. */
@Service
@RequiredArgsConstructor
public class AdminNetworkGraphView {

    private final TransitGraph transitGraph;
    private final TrackLines trackLines;
    private ServedGraph builtFrom;
    private AdminNetworkGraph built;

    /** Kept until the next reload, as routing every connection takes a while. */
    public synchronized AdminNetworkGraph get() {
        ServedGraph served = transitGraph.served();
        if (served != builtFrom) {
            built = build(served);
            builtFrom = served;
        }
        return built;
    }

    private AdminNetworkGraph build(ServedGraph served) {
        TimetableStore store = served.store();
        double[] tripsPerDay = tripsPerDay(store);
        double[] stationTrains = new double[store.stations().size()];
        Map<Long, Double> connections = connections(store, tripsPerDay, stationTrains);
        connections.keySet().removeIf(connection -> !inEurope(served, store, stationIndex(connection, true))
                || !inEurope(served, store, stationIndex(connection, false)));
        int[] viewIndex = new int[store.stations().size()];
        Arrays.fill(viewIndex, -1);
        for (long connection : connections.keySet()) {
            viewIndex[stationIndex(connection, true)] = 0;
            viewIndex[stationIndex(connection, false)] = 0;
        }
        List<StationNode> stations = stations(served, store, viewIndex, stationTrains);
        List<ConnectionEdge> edges = edges(connections, viewIndex);
        return AdminNetworkGraph.builder()
                .stations(stations)
                .connections(edges)
                .stretches(PrototypeTrackTraffic.of(stations, edges, trackLines))
                .build();
    }

    /** Per trip: its running days over all days of its feed, so 1 for a daily train. */
    private static double[] tripsPerDay(TimetableStore store) {
        Map<String, ServiceDays> feedDays = new HashMap<>();
        for (int trip = 0; trip < store.tripCount(); trip++) {
            ServiceDays days = store.dayPatterns().days(store.dayPattern(trip));
            if (days != ServiceDays.EVERY_DAY) feedDays.merge(StopIds.source(store.tripId(trip)), days, ServiceDays::union);
        }
        double[] perDay = new double[store.tripCount()];
        for (int trip = 0; trip < perDay.length; trip++) {
            ServiceDays days = store.dayPatterns().days(store.dayPattern(trip));
            perDay[trip] = days == ServiceDays.EVERY_DAY ? 1
                    : (double) days.dayCount() / feedDays.get(StopIds.source(store.tripId(trip))).dayCount();
        }
        return perDay;
    }

    /** Also false without coordinates. Leaves out Morocco, Israel and the Caucasus. */
    private static boolean inEurope(ServedGraph served, TimetableStore store, int index) {
        Station station = served.station(store.stations().id(index));
        return station != null && station.getLatitude() != null && station.getLongitude() != null
                && station.getLatitude() > 36 && station.getLatitude() < 72
                && station.getLongitude() > -11 && station.getLongitude() < 40;
    }

    private static Map<Long, Double> connections(TimetableStore store, double[] tripsPerDay, double[] stationTrains) {
        Map<Long, Double> connections = new HashMap<>();
        for (int trip = 0; trip < store.tripCount(); trip++) {
            int end = store.endEvent(trip);
            for (int event = store.firstEvent(trip); event < end; event++) {
                int station = store.station(event);
                stationTrains[station] += tripsPerDay[trip];
                if (event + 1 >= end) continue;
                int next = store.station(event + 1);
                if (next == station) continue;
                connections.merge(connectionKey(Math.min(station, next), Math.max(station, next)), tripsPerDay[trip],
                        Double::sum);
            }
        }
        return new TreeMap<>(connections);
    }

    /** Numbers the connected stations (marked 0 in viewIndex) in store order and returns them. */
    private static List<StationNode> stations(ServedGraph served, TimetableStore store, int[] viewIndex,
                                              double[] stationTrains) {
        List<StationNode> stations = new ArrayList<>();
        for (int index = 0; index < viewIndex.length; index++) {
            if (viewIndex[index] < 0) continue;
            String id = store.stations().id(index);
            Station station = served.station(id);
            viewIndex[index] = stations.size();
            String name = station == null || station.getName() == null ? id : station.getName();
            stations.add(new StationNode(id, name, station == null ? null : station.getCountry(),
                    station == null ? null : station.getLatitude(), station == null ? null : station.getLongitude(),
                    stationTrains[index]));
        }
        return stations;
    }

    private static List<ConnectionEdge> edges(Map<Long, Double> connections, int[] viewIndex) {
        return connections.entrySet().stream()
                .map(entry -> new ConnectionEdge(viewIndex[stationIndex(entry.getKey(), true)],
                        viewIndex[stationIndex(entry.getKey(), false)], entry.getValue()))
                .toList();
    }

    private static long connectionKey(int from, int to) {
        return ((long) from << Integer.SIZE) | (to & 0xffff_ffffL);
    }

    private static int stationIndex(long connection, boolean from) {
        return from ? (int) (connection >>> Integer.SIZE) : (int) connection;
    }
}
