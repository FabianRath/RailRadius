package com.railradius.service;

import com.railradius.model.Station;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The served graph: one snapshot of the merged rail network that the app answers from. A load replaces it whole
 * ({@link TransitGraph#serve}), so a reader that holds one never sees it change. All IDs are canonical stop/trip IDs.
 *
 * @param stations the stations of the store; those only lines without timetable serve are in lines (#297)
 * @param translatedNames stop ID -> its names in other languages, from the feeds' translations.txt
 * @param tripInfos train number, headsign and operator of each store trip; none on a browser's graph
 * @param feeds how long each feed runs, sorted by source
 * @param lines what the network reach rides: the store's trips and the lines without timetable (#297)
 */
record ServedGraph(Map<String, Station> stations, Map<String, Set<String>> translatedNames,
                   TripInfos tripInfos, TimetableStore store, List<FeedTimespan> feeds,
                   StationSearchIndex.Index searchIndex, LineNetwork lines) {

    static final ServedGraph EMPTY = new ServedGraph(Map.of(), Map.of(), TripInfos.EMPTY, TimetableStore.empty(),
            List.of(), StationSearchIndex.Index.EMPTY);

    /** Without lines that have no timetable. */
    ServedGraph(Map<String, Station> stations, Map<String, Set<String>> translatedNames, TripInfos tripInfos,
                TimetableStore store, List<FeedTimespan> feeds, StationSearchIndex.Index searchIndex) {
        this(stations, translatedNames, tripInfos, store, feeds, searchIndex, LineNetwork.timetabled(store));
    }

    /** @param lines on the store of data */
    static ServedGraph of(BinaryCacheStore.BinaryCacheData data, LineNetwork lines) {
        Map<String, Station> stations = new HashMap<>();
        data.stations().forEach(station -> stations.put(station.getId(), station));
        TimetableStore store = data.store();
        Map<String, Set<String>> translatedNames = new HashMap<>(data.translatedNames());
        data.displayNames().forEach((stopId, name) -> {
            Station station = stations.get(stopId);
            stations.put(stopId, station.withName(name));
            // The feed's own name still finds the station
            Set<String> searchNames = new HashSet<>(translatedNames.getOrDefault(stopId, Set.of()));
            searchNames.add(station.getName());
            translatedNames.put(stopId, searchNames);
        });
        return new ServedGraph(Collections.unmodifiableMap(stations), Collections.unmodifiableMap(translatedNames),
                data.tripInfos(), store,
                data.feeds(), StationSearchIndex.build(stations.values(), translatedNames, lines), lines);
    }

    /**
     * The graph a browser searches on: no translated names, trip infos, feeds or name index, which the server keeps.
     * It builds no name index, so the browser engine never reaches the index's patterns, which it cannot compile.
     */
    static ServedGraph of(BrowserDataFile.BrowserData data) {
        Map<String, Station> stations = new HashMap<>();
        data.stations().forEach(station -> stations.put(station.getId(), station));
        return new ServedGraph(Collections.unmodifiableMap(stations), Map.of(), TripInfos.EMPTY, data.store(),
                List.of(), StationSearchIndex.Index.EMPTY);
    }

    /** The station, also one only lines without timetable serve; null for an unknown one. */
    Station station(String stopId) {
        Station station = stations.get(stopId);
        return station != null ? station : lines.addedStation(stopId).orElse(null);
    }

    Set<String> translatedNamesOf(String stopId) {
        return translatedNames.getOrDefault(stopId, Set.of());
    }

    /** Empty for a trip the graph has no info of, as on a browser's graph. */
    Optional<TripInfo> tripInfo(int trip) {
        if (lines.isUntimed(trip)) return Optional.of(lines.untimedInfo(trip));
        return trip < tripInfos.size() ? Optional.of(tripInfos.get(trip)) : Optional.empty();
    }
}
