package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.util.StopIds;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * What {@link StoreComparison} compares of a store: small enough to hold two of them, where two stores would need
 * twice the memory.
 *
 * @param stations       the stations trains stop at, by ID
 * @param trainsAtStation trips that stop there, by station ID
 * @param trainsByFeed   trains a day over the next 4 weeks, by source
 * @param minutesByStart the journey shown to each station reached with 2 changes, by start and station ID
 */
record StoreSummary(Map<String, ServedPlace> stations, Map<String, Integer> trainsAtStation,
                    Map<String, Integer> trainsByFeed, Map<String, Map<String, Integer>> minutesByStart) {

    private static final int MAX_TRANSFERS = 2;

    /**
     * @param startIds gets the summary still without journeys and names the starts to search from; those that are no
     *                 station of the store are left out
     */
    static StoreSummary read(Path storeFile, LocalDate today, String engineDirectory,
                             Function<StoreSummary, List<String>> startIds) throws IOException {
        TransitGraph graph = TransitGraph.withToday(today);
        graph.serve(new BinaryCacheStore(storeFile.toString()).load()
                .orElseThrow(() -> new IOException("No usable store " + storeFile)));
        TimetableStore store = graph.served().store();
        Map<String, ServedPlace> stations = new HashMap<>();
        Map<String, Integer> trainsAtStation = new HashMap<>();
        for (int i = 0; i < store.stations().size(); i++) {
            int trains = store.stoppingTripCount(i, NetworkMode.LIVE);
            if (trains == 0) continue;
            Station station = graph.getStation(store.stations().id(i));
            stations.put(station.getId(), new ServedPlace(station.getId(), station.getName(), station.getLatitude(),
                    station.getLongitude()));
            trainsAtStation.put(station.getId(), trains);
        }
        StoreSummary summary = new StoreSummary(stations, trainsAtStation,
                trainsByFeed(store, (int) today.toEpochDay()), Map.of());
        return new StoreSummary(stations, trainsAtStation, summary.trainsByFeed,
                minutesByStart(graph, startIds.apply(summary), engineDirectory));
    }

    private static Map<String, Integer> trainsByFeed(TimetableStore store, int today) {
        Map<String, Integer> trainDays = new HashMap<>();
        for (int trip = 0; trip < store.tripCount(); trip++) {
            if (!store.ridesIn(NetworkMode.LIVE, trip)) continue;
            ServiceDays days = store.dayPatterns().days(store.dayPattern(trip));
            trainDays.merge(StopIds.source(store.tripId(trip)), days.dayCountWithin(today, FeedProfile.DAYS),
                    Integer::sum);
        }
        trainDays.replaceAll((source, days) -> FeedProfile.perDay(days));
        return trainDays;
    }

    private static Map<String, Map<String, Integer>> minutesByStart(TransitGraph graph, List<String> startIds,
                                                                    String engineDirectory) {
        NativeReachabilitySearch search = new NativeReachabilitySearch(graph, engineDirectory);
        Map<String, Map<String, Integer>> minutesByStart = new LinkedHashMap<>();
        // Native memory, which the collector does not free: the next store of the refresh needs it
        try {
            for (String startId : startIds) {
                if (graph.getStation(startId) == null) continue;
                Map<String, Integer> minutes = new HashMap<>();
                SearchOptions options = new SearchOptions(startId, MAX_TRANSFERS,
                        SearchOptions.DEFAULT_MIN_TRANSFER_MINUTES,
                        SearchOptions.DEFAULT_MAX_TRANSFER_MINUTES, NetworkMode.LIVE, SearchHorizon.FOUR_WEEKS);
                search.search(options, NativeReachabilitySearch.NO_DEADLINE, roundPaths -> {})
                        .forEachStation((stationId, paths) ->
                                minutes.put(stationId, paths.getFirst().durationMinutes()));
                minutesByStart.put(startId, minutes);
            }
        } finally {
            search.freeTimetables();
        }
        return minutesByStart;
    }

    Set<String> idsNotIn(StoreSummary other) {
        Set<String> ids = new HashSet<>(stations.keySet());
        ids.removeAll(other.stations.keySet());
        return ids;
    }
}
