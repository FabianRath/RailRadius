package com.railradius.service;

import com.railradius.dto.FoundStations;
import com.railradius.model.Station;
import com.railradius.service.ShownStations.Found;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Gatherers;
import java.util.stream.IntStream;

/** Puts the stations a search shows into the stream's events: by number of changes, each event of a bounded size. */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
final class StationBatches {

    // Every event is flushed on its own through gzip, so many small ones cost time and bytes
    static final int MAX_STATIONS = 1_000;

    /**
     * The events of the stations a search newly showed.
     *
     * @param labelledRegion the region whose {@link StationLabels} the client has; null for none
     */
    static List<FoundStations> of(ShownStations shown, String labelledRegion, List<Found> stations) {
        List<FoundStations> batches = new ArrayList<>();
        stations.stream().collect(Collectors.groupingBy(found -> found.path().transfers(), TreeMap::new,
                Collectors.toList())).forEach((transfers, found) -> {
            found.stream().gather(Gatherers.windowFixed(MAX_STATIONS))
                    .forEach(batch -> batches.add(batch(shown, labelledRegion, transfers, batch)));
        });
        return batches;
    }

    /** The same for a page that asks for numbers, one event per number of changes: a packed station takes few bytes. */
    static List<FoundStations> of(ShownStations shown, NumberedAnswer answer, List<Found> stations) {
        List<FoundStations> batches = new ArrayList<>();
        stations.stream().collect(Collectors.groupingBy(found -> found.path().transfers(), TreeMap::new,
                Collectors.toList())).forEach((transfers, found) -> {
            Map<Boolean, List<Found>> byNumber = found.stream().collect(Collectors.partitioningBy(answer::has));
            FoundStations.FoundStationsBuilder batch = FoundStations.builder().transfers(transfers);
            if (!byNumber.get(true).isEmpty()) {
                batch.table(answer.tableOnce()).packed(answer.pack(transfers, byNumber.get(true)));
            }
            batches.add(batch.others(byNumber.get(false).stream().map(shown::summary).toList()).build());
        });
        return batches;
    }

    private static FoundStations batch(ShownStations shown, String labelledRegion, int transfers,
                                       List<Found> stations) {
        Map<Boolean, List<Found>> byLabel = stations.stream()
                .collect(Collectors.partitioningBy(found -> hasLabel(labelledRegion, found)));
        List<Found> labelled = byLabel.get(true);
        // All of a search's stations are counted, or none
        boolean counted = labelled.stream().allMatch(found -> found.path().frequency().isCounted());
        boolean endsEarly = labelled.stream().anyMatch(found -> found.path().frequency().endsEarly());
        return FoundStations.builder()
                .transfers(transfers)
                .ids(labelled.stream().map(found -> found.station().getId()).toList())
                .minutes(shown.mode().hasTimes()
                        ? labelled.stream().map(found -> found.path().durationMinutes()).toList() : null)
                .days(counted ? frequencies(labelled, Frequency::days) : null)
                .departures(counted ? frequencies(labelled, Frequency::departures) : null)
                .coveredDays(endsEarly ? frequencies(labelled, Frequency::coveredDays) : null)
                // A stored result knows of estimated trains in the network reach too, which has no days to estimate
                .estimated(places(labelled, found -> shown.mode().hasTimes() && found.path().estimated()))
                .untimed(places(labelled, found -> found.path().untimed()))
                .others(byLabel.get(false).stream().map(shown::summary).toList())
                .build();
    }

    private static boolean hasLabel(String labelledRegion, Found found) {
        Station station = found.station();
        return found.listed() && station.hasCoordinates() && StoreRegion.regionOf(station).equals(labelledRegion);
    }

    private static List<Integer> frequencies(List<Found> stations, Function<Frequency, Integer> value) {
        return stations.stream().map(found -> value.apply(found.path().frequency())).toList();
    }

    private static List<Integer> places(List<Found> stations, Predicate<Found> holds) {
        return IntStream.range(0, stations.size()).filter(i -> holds.test(stations.get(i))).boxed().toList();
    }
}
