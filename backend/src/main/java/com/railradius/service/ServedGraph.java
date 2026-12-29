package com.railradius.service;

import com.railradius.model.Station;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The served graph: one snapshot of the merged rail network that the app answers from. A load replaces it whole
 * ({@link TransitGraph#serve}), so a reader that holds one never sees it change. All IDs are canonical stop/trip IDs.
 *
 * @param stations the stations of the store; those only lines without timetable serve are in lines (#297)
 * @param tripInfos train number, headsign and operator of each store trip
 * @param feeds how long each feed runs, sorted by source
 * @param lines what the network reach rides: the store's trips and the lines without timetable (#297)
 */
record ServedGraph(Map<String, Station> stations, TripInfos tripInfos, TimetableStore store, List<FeedTimespan> feeds,
                   StationSearchIndex.Index searchIndex, LineNetwork lines) {

    static final ServedGraph EMPTY = empty(TimetableStore.empty());

    private static ServedGraph empty(TimetableStore store) {
        return new ServedGraph(Map.of(), TripInfos.EMPTY, store, List.of(), StationSearchIndex.Index.EMPTY,
                LineNetwork.timetabled(store));
    }

    /**
     * @param lines on the store of data
     * @param localizer gives the names the page shows (#205), which find their station too
     */
    static ServedGraph of(BinaryCacheStore.BinaryCacheData data, LineNetwork lines, StationNameLocalizer localizer) {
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
        addShownNames(translatedNames, stations.values(), lines, localizer);
        return new ServedGraph(Collections.unmodifiableMap(stations), data.tripInfos(), store, data.feeds(),
                StationSearchIndex.build(stations.values(), translatedNames, lines), lines);
    }

    private static void addShownNames(Map<String, Set<String>> searchNames, Collection<Station> stations,
                                      LineNetwork lines, StationNameLocalizer localizer) {
        List<Station> named = Stream.concat(stations.stream(), lines.addedStations().stream()).toList();
        for (String language : localizer.languages()) {
            localizer.names(named, language).forEach((stopId, name) -> searchNames.merge(stopId, Set.of(name),
                    (known, added) -> Stream.concat(known.stream(), added.stream()).collect(Collectors.toSet())));
        }
    }

    /** The station, also one only lines without timetable serve; null for an unknown one. */
    Station station(String stopId) {
        Station station = stations.get(stopId);
        return station != null ? station : lines.addedStation(stopId).orElse(null);
    }

    /** Empty for a trip the graph has no info of. */
    Optional<TripInfo> tripInfo(int trip) {
        if (lines.isUntimed(trip)) return Optional.of(lines.untimedInfo(trip));
        return trip < tripInfos.size() ? Optional.of(tripInfos.get(trip)) : Optional.empty();
    }
}
