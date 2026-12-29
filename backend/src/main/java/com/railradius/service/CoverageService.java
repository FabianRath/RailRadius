package com.railradius.service;

import com.railradius.dto.Coverage;
import com.railradius.util.StopIds;

import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * The countries the loaded data covers in a mode: the home country of each feed with a trip the mode rides. A
 * cross-border train's last stops abroad don't count, as only those few stations of that country are there. In the
 * live mode an expired feed doesn't count either, as its trains have all run (#211); the theoretical mode rides them
 * (#280).
 */
final class CoverageService {

    private CoverageService() {
    }

    static Map<NetworkMode, Coverage> byMode(ServedGraph served) {
        Map<String, String> homes = HomeCountries.bySource(served.stations().values());
        Map<NetworkMode, Set<String>> sourcesWithTrips = sourcesWithTrips(served.store());
        Map<NetworkMode, Coverage> coverages = new EnumMap<>(NetworkMode.class);
        sourcesWithTrips.forEach((mode, sources) -> coverages.put(mode, Coverage.builder()
                .countries(homes.entrySet().stream()
                        .filter(home -> sources.contains(home.getKey()))
                        .map(Map.Entry::getValue)
                        .distinct()
                        .sorted()
                        .toList())
                .build()));
        return coverages;
    }

    /** Trip IDs are canonical like stop IDs, so each names the feed it came from. */
    private static Map<NetworkMode, Set<String>> sourcesWithTrips(TimetableStore store) {
        Map<NetworkMode, Set<String>> sources = new EnumMap<>(NetworkMode.class);
        for (NetworkMode mode : NetworkMode.values()) {
            sources.put(mode, new HashSet<>());
        }
        for (int trip = 0; trip < store.tripCount(); trip++) {
            String source = null;
            for (NetworkMode mode : NetworkMode.values()) {
                if (!store.ridesIn(mode, trip)) continue;
                if (source == null) source = StopIds.source(store.tripId(trip));
                sources.get(mode).add(source);
            }
        }
        return sources;
    }
}
