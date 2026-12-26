package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.StopIds;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.stream.Collectors;

/**
 * One region's part of the served store (#258): its trips, events and stations, each a contiguous range, as
 * {@link MergedTrips} numbers them. A region's browser file holds positions relative to these ranges, so the server
 * adds a range's start to a browser's ride position.
 */
record StoreRegion(String name, int firstTrip, int endTrip, int firstEvent, int endEvent, int firstStation,
                   int endStation) {

    /** Each region of the served store, in store order; none for a store without stations. */
    static List<StoreRegion> of(ServedGraph served) {
        TimetableStore store = served.store();
        Map<String, int[]> stationRanges = ranges(store.stations().size(),
                station -> regionOf(served, store.stations().id(station)));
        Map<String, int[]> tripRanges = ranges(store.tripCount(),
                trip -> regionOf(served, store.stations().id(store.station(store.firstEvent(trip)))));
        List<StoreRegion> regions = new ArrayList<>(stationRanges.size());
        stationRanges.forEach((name, stations) -> {
            int[] trips = tripRanges.getOrDefault(name, new int[] {0, 0});
            regions.add(new StoreRegion(name, trips[0], trips[1], store.firstEvent(trips[0]),
                    store.firstEvent(trips[1]), stations[0], stations[1]));
        });
        return regions;
    }

    int tripCount() {
        return endTrip - firstTrip;
    }

    int eventCount() {
        return endEvent - firstEvent;
    }

    int stationCount() {
        return endStation - firstStation;
    }

    /** The region's station index of a store station, which must be one of the region's. */
    int stationOf(int storeStation) {
        if (storeStation < firstStation || storeStation >= endStation) {
            throw new IllegalStateException("Station " + storeStation + " is not in region " + name);
        }
        return storeStation - firstStation;
    }

    /**
     * The feeds of each region's stations and trips, by their IDs' source. A feed none of whose IDs is left in any
     * region (each of its stations and trips merged into another feed's) counts for every region, so a notice never
     * leaves out a feed its data may come from.
     */
    static Map<StoreRegion, List<FeedTimespan>> feedsByRegion(ServedGraph served, List<StoreRegion> regions) {
        Map<StoreRegion, List<FeedTimespan>> feeds = new HashMap<>();
        // A graph without feeds may have a store without trip IDs, as a browser's has
        if (served.feeds().isEmpty()) {
            regions.forEach(region -> feeds.put(region, List.of()));
            return feeds;
        }
        Map<StoreRegion, Set<String>> sources = new HashMap<>();
        regions.forEach(region -> sources.put(region, region.sources(served.store())));
        Set<String> anywhere = sources.values().stream().flatMap(Set::stream).collect(Collectors.toSet());
        sources.forEach((region, own) -> feeds.put(region, served.feeds().stream()
                .filter(feed -> own.contains(feed.source()) || !anywhere.contains(feed.source())).toList()));
        return feeds;
    }

    /** West, south, east and north of the region's stations with coordinates; null if none has any. */
    double[] bounds(ServedGraph served) {
        double[] bounds = null;
        for (int station = firstStation; station < endStation; station++) {
            Station found = served.station(served.store().stations().id(station));
            if (found.getLatitude() == null || found.getLongitude() == null) continue;
            double latitude = found.getLatitude();
            double longitude = found.getLongitude();
            if (bounds == null) {
                bounds = new double[] {longitude, latitude, longitude, latitude};
            } else {
                bounds[0] = Math.min(bounds[0], longitude);
                bounds[1] = Math.min(bounds[1], latitude);
                bounds[2] = Math.max(bounds[2], longitude);
                bounds[3] = Math.max(bounds[3], latitude);
            }
        }
        return bounds;
    }

    private Set<String> sources(TimetableStore store) {
        Set<String> sources = new HashSet<>();
        for (int station = firstStation; station < endStation; station++) {
            sources.add(StopIds.source(store.stations().id(station)));
        }
        for (int trip = firstTrip; trip < endTrip; trip++) {
            sources.add(StopIds.source(store.tripId(trip)));
        }
        return sources;
    }

    /** A station without a region (a graph built without {@link NetworkRegions}) is in {@link NetworkRegions#OTHER}. */
    static String regionOf(ServedGraph served, String stationId) {
        Station station = Objects.requireNonNull(served.station(stationId), stationId);
        return Objects.requireNonNullElse(station.getRegion(), NetworkRegions.OTHER);
    }

    /** Each region's range [start, end) of the positions 0 to count, in order; each must be contiguous. */
    private static Map<String, int[]> ranges(int count, IntFunction<String> regionAt) {
        Map<String, int[]> ranges = new LinkedHashMap<>();
        int[] current = null;
        String currentRegion = null;
        for (int position = 0; position < count; position++) {
            String region = regionAt.apply(position);
            if (!region.equals(currentRegion)) {
                if (ranges.containsKey(region)) {
                    throw new IllegalStateException("Region " + region + " is not contiguous in the store");
                }
                current = new int[] {position, position};
                ranges.put(region, current);
                currentRegion = region;
            }
            current[1] = position + 1;
        }
        return ranges;
    }
}
