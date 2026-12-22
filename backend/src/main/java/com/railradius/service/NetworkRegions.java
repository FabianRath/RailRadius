package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.ResourceLines;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Gives every station the region of its network (#257): the stations a chain of trips connects form one network, and
 * it takes the region ({@code regions.txt}) that most of its stations in listed countries count for, {@link #OTHER}
 * if none lies in a listed country. So no trip and no merged station crosses two regions, whatever the regions' borders say.
 */
@Component
@Slf4j
public class NetworkRegions {

    static final String OTHER = "other";
    private static final String REGIONS_RESOURCE = "/regions.txt";

    private final Map<String, String> regionByCountry;

    public NetworkRegions() {
        this(regionsByCountry(ResourceLines.readUnderHeadings(REGIONS_RESOURCE)));
    }

    NetworkRegions(Map<String, String> regionByCountry) {
        this.regionByCountry = Map.copyOf(regionByCountry);
    }

    private static Map<String, String> regionsByCountry(List<ResourceLines.HeadedLine> lines) {
        Map<String, String> regions = new HashMap<>();
        for (ResourceLines.HeadedLine line : lines) {
            if (line.heading() == null) throw new IllegalStateException("Countries without a region: " + line.line());
            for (String country : line.line().split("\\s+")) {
                String before = regions.put(country, line.heading());
                if (before != null) throw new IllegalStateException(country + " is in two regions in regions.txt");
            }
        }
        return regions;
    }

    /** Sets the region of every station of the merged network. */
    void assign(RailNetwork network) {
        List<Station> stations = List.copyOf(network.stations());
        Map<String, Integer> indexes = new HashMap<>(stations.size() * 2);
        for (int i = 0; i < stations.size(); i++) {
            indexes.put(stations.get(i).getId(), i);
        }
        int[] parent = connectedByTrips(network, indexes);
        // Per network (its root station), how many of its stations lie in each region's countries
        Map<Integer, Map<String, Integer>> counts = new HashMap<>();
        for (int i = 0; i < stations.size(); i++) {
            Map<String, Integer> networkCounts = counts.computeIfAbsent(root(parent, i), k -> new TreeMap<>());
            String country = stations.get(i).getCountry();
            String region = country == null ? null : regionByCountry.get(country);
            if (region != null) networkCounts.merge(region, 1, Integer::sum);
        }
        Map<Integer, String> networkRegion = new HashMap<>(counts.size() * 2);
        counts.forEach((root, regionCounts) -> networkRegion.put(root, regionOf(regionCounts)));
        Map<String, Integer> stationsPerRegion = new TreeMap<>();
        for (int i = 0; i < stations.size(); i++) {
            String region = networkRegion.get(root(parent, i));
            stations.get(i).setRegion(region);
            stationsPerRegion.merge(region, 1, Integer::sum);
        }
        log.info("Regions: {} stations each, in {} networks", stationsPerRegion, counts.size());
    }

    /** Union-find parents: the stations each trip calls at are one set. */
    private static int[] connectedByTrips(RailNetwork network, Map<String, Integer> indexes) {
        int[] parent = new int[indexes.size()];
        for (int i = 0; i < parent.length; i++) {
            parent[i] = i;
        }
        for (String tripId : network.tripIds()) {
            Integer first = null;
            for (String stopId : network.getStopsOnTrip(tripId)) {
                Integer station = indexes.get(stopId);
                if (station == null) continue;
                if (first == null) {
                    first = station;
                } else {
                    parent[root(parent, station)] = root(parent, first);
                }
            }
        }
        return parent;
    }

    private static int root(int[] parent, int station) {
        int node = station;
        while (parent[node] != node) {
            parent[node] = parent[parent[node]];
            node = parent[node];
        }
        return node;
    }

    /** The region with the most stations, the first by name on a tie; {@link #OTHER} if there are none. */
    private static String regionOf(Map<String, Integer> regionCounts) {
        if (regionCounts.isEmpty()) return OTHER;
        String region = regionCounts.entrySet().stream()
                .max(Map.Entry.<String, Integer>comparingByValue()
                        .thenComparing(Map.Entry.comparingByKey(Comparator.reverseOrder())))
                .orElseThrow().getKey();
        if (regionCounts.size() > 1) {
            log.info("One network joins the regions {} (stations per region); it goes to {}", regionCounts, region);
        }
        return region;
    }
}
