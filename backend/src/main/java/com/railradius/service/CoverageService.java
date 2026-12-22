package com.railradius.service;

import com.railradius.dto.Coverage;
import com.railradius.util.StopIds;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * The countries the loaded data covers in a mode: the home country of each feed with a trip the mode rides. A
 * cross-border train's last stops abroad don't count, as only those few stations of that country are there. In the
 * live mode an expired feed doesn't count either, as its trains have all run (#211); the theoretical mode rides them
 * (#280).
 */
@Service
@RequiredArgsConstructor
public class CoverageService {

    private final TransitGraph transitGraph;

    public Coverage coverage(NetworkMode mode) {
        Set<String> sourcesWithTrips = sourcesWithTrips(transitGraph.timetableStore(), mode);
        return Coverage.builder()
                .countries(HomeCountries.bySource(transitGraph.getAllStations().values()).entrySet().stream()
                        .filter(home -> sourcesWithTrips.contains(home.getKey()))
                        .map(Map.Entry::getValue)
                        .distinct()
                        .sorted()
                        .toList())
                .build();
    }

    /** Trip IDs are canonical like stop IDs, so each names the feed it came from. */
    private static Set<String> sourcesWithTrips(TimetableStore store, NetworkMode mode) {
        return IntStream.range(0, store.tripCount())
                .filter(trip -> store.ridesIn(mode, trip))
                .mapToObj(trip -> StopIds.source(store.tripId(trip)))
                .collect(Collectors.toSet());
    }
}
