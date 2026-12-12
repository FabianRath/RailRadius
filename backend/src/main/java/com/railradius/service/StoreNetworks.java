package com.railradius.service;

import java.util.Arrays;

/**
 * The connected networks of a {@link TimetableStore}: sets of stations that trips connect, with their trips. A search
 * never leaves its start's network, so the work it does per round over all trips or stations can stay within it, as
 * the world's data grows (#241). A network's stations lie within one range of station indexes, which may also hold
 * other networks' stations, since a region's stations are contiguous (#258) but networks within it are not.
 */
final class StoreNetworks {

    private static final int NONE = -1;

    /**
     * A network: its trips, positions firstTrip up to endTrip of the shared trips array, in trip order, and the range
     * of station indexes its stations lie in.
     */
    record Network(int[] trips, int firstTrip, int endTrip, int firstStation, int endStation) {

        static final Network EMPTY = new Network(new int[0], 0, 0, 0, 0);

        int tripCount() {
            return endTrip - firstTrip;
        }
    }

    private final int[] stationNetwork;
    private final Network[] networks;

    private StoreNetworks(int[] stationNetwork, Network[] networks) {
        this.stationNetwork = stationNetwork;
        this.networks = networks;
    }

    /** Union-find over the stations each trip stops at. A station no trip stops at is in no network. */
    static StoreNetworks of(TimetableStore store) {
        int stationCount = store.stations().size();
        int[] parent = new int[stationCount];
        Arrays.setAll(parent, station -> station);
        boolean[] stopped = new boolean[stationCount];
        for (int trip = 0; trip < store.tripCount(); trip++) {
            int root = NONE;
            for (int event = store.firstEvent(trip); event < store.endEvent(trip); event++) {
                int station = store.station(event);
                stopped[station] = true;
                int other = find(parent, station);
                if (root == NONE || other == root) {
                    root = other;
                    continue;
                }
                parent[Math.max(root, other)] = Math.min(root, other);
                root = Math.min(root, other);
            }
        }
        int[] stationNetwork = new int[stationCount];
        int[] networkOfRoot = new int[stationCount];
        Arrays.fill(networkOfRoot, NONE);
        int count = 0;
        for (int station = 0; station < stationCount; station++) {
            if (!stopped[station]) {
                stationNetwork[station] = NONE;
                continue;
            }
            int root = find(parent, station);
            if (networkOfRoot[root] == NONE) networkOfRoot[root] = count++;
            stationNetwork[station] = networkOfRoot[root];
        }
        return new StoreNetworks(stationNetwork, networks(store, stationNetwork, count));
    }

    /** The network of the station's trips; {@link Network#EMPTY} for a station no trip stops at. */
    Network of(int station) {
        int network = stationNetwork[station];
        return network == NONE ? Network.EMPTY : networks[network];
    }

    long sizeBytes() {
        return (long) stationNetwork.length * Integer.BYTES
                + (networks.length == 0 ? 0 : (long) networks[0].trips().length * Integer.BYTES);
    }

    private static Network[] networks(TimetableStore store, int[] stationNetwork, int count) {
        int[] tripStart = new int[count + 1];
        int[] firstStation = new int[count];
        int[] endStation = new int[count];
        Arrays.fill(firstStation, Integer.MAX_VALUE);
        for (int station = 0; station < stationNetwork.length; station++) {
            int network = stationNetwork[station];
            if (network == NONE) continue;
            firstStation[network] = Math.min(firstStation[network], station);
            endStation[network] = station + 1;
        }
        for (int trip = 0; trip < store.tripCount(); trip++) {
            if (store.endEvent(trip) > store.firstEvent(trip)) tripStart[networkOf(store, stationNetwork, trip) + 1]++;
        }
        for (int network = 0; network < count; network++) {
            tripStart[network + 1] += tripStart[network];
        }
        int[] trips = new int[tripStart[count]];
        int[] next = Arrays.copyOf(tripStart, count);
        for (int trip = 0; trip < store.tripCount(); trip++) {
            if (store.endEvent(trip) > store.firstEvent(trip)) {
                trips[next[networkOf(store, stationNetwork, trip)]++] = trip;
            }
        }
        Network[] networks = new Network[count];
        for (int network = 0; network < count; network++) {
            networks[network] = new Network(trips, tripStart[network], tripStart[network + 1], firstStation[network],
                    endStation[network]);
        }
        return networks;
    }

    private static int networkOf(TimetableStore store, int[] stationNetwork, int trip) {
        return stationNetwork[store.station(store.firstEvent(trip))];
    }

    private static int find(int[] parent, int station) {
        int root = station;
        while (parent[root] != root) root = parent[root];
        while (parent[station] != root) {
            int next = parent[station];
            parent[station] = root;
            station = next;
        }
        return root;
    }
}
