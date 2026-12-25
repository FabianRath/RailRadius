package com.railradius.service;

import com.railradius.dto.FoundStations;
import com.railradius.dto.ReachableStationSummary;
import com.railradius.model.Station;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Puts the stations a search shows into the stream's events: by number of changes, each event of a bounded size. */
final class StationBatches {

    // Every event is flushed on its own through gzip, so many small ones cost time and bytes
    static final int MAX_STATIONS = 1_000;

    private StationBatches() {
    }

    /**
     * The events of the stations a search on the graph found.
     *
     * @param labelledRegion the region whose {@link StationLabels} the client has; null for none
     */
    static List<FoundStations> of(ServedGraph served, String labelledRegion, List<ReachableStationSummary> stations) {
        List<FoundStations> batches = new ArrayList<>();
        stations.stream().collect(Collectors.groupingBy(ReachableStationSummary::getTransfers, TreeMap::new,
                Collectors.toList())).forEach((transfers, found) -> {
            for (int from = 0; from < found.size(); from += MAX_STATIONS) {
                List<ReachableStationSummary> batch =
                        found.subList(from, Math.min(from + MAX_STATIONS, found.size()));
                batches.add(batch(served, labelledRegion, transfers, batch));
            }
        });
        return batches;
    }

    private static FoundStations batch(ServedGraph served, String labelledRegion, int transfers,
                                       List<ReachableStationSummary> stations) {
        Map<Boolean, List<ReachableStationSummary>> byLabel = stations.stream()
                .collect(Collectors.partitioningBy(station -> hasLabel(served, labelledRegion, station)));
        List<ReachableStationSummary> labelled = byLabel.get(true);
        boolean timed = labelled.stream().noneMatch(station -> station.getTotalDurationMinutes() == null);
        return FoundStations.builder()
                .transfers(transfers)
                .ids(labelled.stream().map(ReachableStationSummary::getStopId).toList())
                .minutes(timed ? minutes(labelled) : null)
                .estimated(places(labelled, station -> station.getEstimatedOnly() != null))
                .untimed(places(labelled, station -> station.getUntimed() != null))
                .others(byLabel.get(false))
                .build();
    }

    private static List<Integer> minutes(List<ReachableStationSummary> stations) {
        return stations.stream().map(ReachableStationSummary::getTotalDurationMinutes).toList();
    }

    private static boolean hasLabel(ServedGraph served, String labelledRegion, ReachableStationSummary found) {
        Station station = served.stations().get(found.getStopId());
        return station != null && StationLabels.has(station)
                && StoreRegion.regionOf(served, station.getId()).equals(labelledRegion);
    }

    private static List<Integer> places(List<ReachableStationSummary> stations,
                                        Predicate<ReachableStationSummary> holds) {
        return IntStream.range(0, stations.size()).filter(i -> holds.test(stations.get(i))).boxed().toList();
    }
}
